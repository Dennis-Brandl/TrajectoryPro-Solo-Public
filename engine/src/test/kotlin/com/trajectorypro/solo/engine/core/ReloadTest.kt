package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.testkit.ReloadScenarios
import com.trajectorypro.solo.engine.testkit.ReloadWorld
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import org.junit.jupiter.api.Test

/**
 * Review Focus 3 — reload safety, on the in-memory store with the GraalJS runner. The scenarios
 * live in the shared [ReloadScenarios] test kit (the device runs them on a file database); here a
 * reload just builds a new [MissionEngine] on the same store and clock.
 */
internal class ReloadTest {
    private class JvmWorld : ReloadWorld {
        override val store: EngineStore = InMemoryEngineStore()
        override val clock = FakeClock(ExecutionHarness.START_MS)
        override var engine = newEngine()
        private fun newEngine() = MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)
        override fun reload() { engine = newEngine() }
    }

    private val scenarios = ReloadScenarios { JvmWorld() }

    @Test
    fun aWaitingUserInteractionSurvivesAReload() = scenarios.aWaitingUserInteractionSurvivesAReload()

    @Test
    fun aTimerGateWith60SecondsLeftSurvivesAReload() = scenarios.aTimerGateWith60SecondsLeftSurvivesAReload()

    @Test
    fun aRepeatingScriptAfterTwoRunsSurvivesAReload() = scenarios.aRepeatingScriptAfterTwoRunsSurvivesAReload()

    @Test
    fun aRunWaitingInsideAChildWorkflowSurvivesAReload() = scenarios.aRunWaitingInsideAChildWorkflowSurvivesAReload()
}
