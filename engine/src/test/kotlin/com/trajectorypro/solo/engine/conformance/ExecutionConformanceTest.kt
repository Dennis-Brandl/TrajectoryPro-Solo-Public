package com.trajectorypro.solo.engine.conformance

import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.testkit.EngineFactory
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.testkit.Fixture
import com.trajectorypro.solo.engine.testkit.KnownSkips
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * Execution conformance: every non-validation fixture of the execution, parameters and resources
 * categories, minus [KnownSkips], restricted to the ids matching [ENABLED]. Since Plan 1 completed,
 * [ENABLED] is `.*` (every fixture); the only exclusions are [KnownSkips]. Narrow it locally to
 * debug one fixture, never in a commit. Runs the shared [ExecutionHarness] on a fresh
 * [InMemoryEngineStore] per fixture with the GraalJS runner.
 */
class ExecutionConformanceTest {
    companion object {
        val ENABLED: List<Regex> = listOf(Regex(".*"))

        /** The JVM engine: GraalJS scripts, UTC. */
        val JVM_ENGINES = EngineFactory { store, clock -> MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC) }

        fun candidates(): List<Fixture> = ExecutionHarness.candidates(ENABLED)
    }

    private val harness = ExecutionHarness(newStore = { InMemoryEngineStore() }, engines = JVM_ENGINES)

    @Test
    fun everyEnabledPatternMatchesAFixture() {
        val all = ExecutionHarness.allExecutionFixtures().map { it.testId }
        for (p in ENABLED) assertTrue(all.any { p.matches(it) }, "pattern $p matches no fixture")
    }

    @TestFactory
    fun executionFixtures(): List<DynamicTest> =
        candidates().map { f ->
            dynamicTest("${f.testId}: ${f.name}") {
                val r = harness.run(f)
                assertTrue(r.pass, r.detail)
            }
        }
}
