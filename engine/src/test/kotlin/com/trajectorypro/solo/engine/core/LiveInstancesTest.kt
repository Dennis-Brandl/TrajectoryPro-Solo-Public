package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class LiveInstancesTest : EngineTestBase() {
    private fun spec(oid: String, stepType: String) =
        wf(oid, listOf(step("s", "START"), step("w", stepType), step("e", "END")), listOf(conn("s", "w"), conn("w", "e")))

    @Test
    fun onlyNonTerminalInstancesAreReturned() {
        val live = run(spec("wf-live", "USER_INTERACTION"))
        val done = run(spec("wf-done", "USER_INTERACTION"))
        submit(done, "w")
        assertEquals("completed", engine.instance(done)!!.status)
        assertEquals(listOf(live), engine.liveInstances().map { it.id })
    }

    @Test
    fun pausedPausingAndStoppingInstancesAreLive() {
        val paused = run(spec("wf-p", "USER_INTERACTION"))
        engine.pause(paused)
        assertEquals("pausing", engine.instance(paused)!!.status)
        assertEquals(listOf(paused), engine.liveInstances().map { it.id })
        engine.pumpUntilQuiet()
        assertEquals("paused", engine.instance(paused)!!.status)
        assertEquals(listOf(paused), engine.liveInstances().map { it.id })

        val stopping = run(spec("wf-s", "USER_INTERACTION"))
        engine.stop(stopping)
        assertEquals("stopping", engine.instance(stopping)!!.status)
        assertEquals(setOf(paused, stopping), engine.liveInstances().map { it.id }.toSet())
    }

    @Test
    fun liveStatusesAreExactlyTheNonTerminalOnes() {
        assertEquals(InstanceStatus.ALL - InstanceStatus.TERMINAL, InstanceStatus.LIVE)
        assertEquals(true, listOf("pausing", "paused", "resuming", "stopping", "aborting", "stopping_cleanup", "aborting_cleanup").all { it in InstanceStatus.LIVE })
    }
}
