package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.core.EngineClock
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.assembleReferenceTrace
import com.trajectorypro.solo.engine.js.JsValues
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.JsonElement

data class FixtureResult(val pass: Boolean, val detail: String? = null)

/**
 * Builds the engine under test on a given store and clock. The factory picks the script runner
 * (GraalJS on the JVM, the sandbox on a device) and the zone (the conformance suites use UTC).
 */
fun interface EngineFactory {
    fun create(store: EngineStore, clock: EngineClock): MissionEngine
}

/**
 * Port of the reference `src/conformance/harness.ts` (`runExecutionFixture`, `compareTrace`,
 * `compareProperties`, `mapWorkflowState`). One fresh store ([newStore]) and engine ([engines]) per
 * fixture; the engine clock is a [FakeClock] that only moves when a test advances it explicitly.
 */
class ExecutionHarness(val newStore: () -> EngineStore, val engines: EngineFactory) {
    companion object {
        /** 2026-01-01T00:00:00.000Z. */
        const val START_MS = 1_767_225_600_000L

        private val CATEGORIES = listOf("execution", "parameters", "resources")
        private val ALL = listOf(Regex(".*"))

        /** Every fixture of the execution, parameters and resources categories. */
        fun allExecutionFixtures(): List<Fixture> = CATEGORIES.flatMap { ConformanceSuite.load(it) }

        /**
         * The fixtures the execution suites run: [allExecutionFixtures] minus [KnownSkips],
         * restricted to the ids matching [enabled] (every id by default), sorted by test id.
         */
        fun candidates(enabled: List<Regex> = ALL): List<Fixture> =
            allExecutionFixtures()
                .filter { it.testId !in KnownSkips.referenceFailures && it.testId !in KnownSkips.deferredToV2 }
                .filter { f -> enabled.any { it.matches(f.testId) } }
                .sortedBy { it.testId }

        fun compareTrace(
            expected: List<FixtureTraceEntry>,
            actual: List<com.trajectorypro.solo.engine.core.ReferenceTraceEntry>,
        ): String? {
            if (expected.size != actual.size) {
                return "Trace length mismatch: expected ${expected.size}, got ${actual.size}\n" +
                    "  Expected: ${expected.map { "${it.stepOid}:${it.state}" }}\n" +
                    "  Actual:   ${actual.map { "${it.stepOid}:${it.state}" }}"
            }
            for (i in expected.indices) {
                val exp = expected[i]
                val act = actual[i]
                if (exp.stepOid != act.stepOid) return "Trace[$i] step_oid: expected \"${exp.stepOid}\", got \"${act.stepOid}\""
                if (exp.state != act.state) return "Trace[$i] state: expected \"${exp.state}\", got \"${act.state}\" (step ${exp.stepOid})"
                // Order/after_action only when the fixture pins them; never timestamp/error.
                if (exp.order != null && exp.order != act.order) return "Trace[$i] order: expected ${exp.order}, got ${act.order} (step ${exp.stepOid})"
                if (exp.afterAction != null && exp.afterAction != act.afterAction) return "Trace[$i] after_action: expected ${exp.afterAction}, got ${act.afterAction} (step ${exp.stepOid})"
            }
            return null
        }

        fun compareProperties(expected: Map<String, String>, actual: Map<String, String>): String? {
            for ((key, expectedValue) in expected) {
                val actualValue = actual[key]
                if (actualValue != expectedValue) return "Property \"$key\": expected \"$expectedValue\", got \"${actualValue ?: "(undefined)"}\""
            }
            return null
        }

        private val STATUS_TO_WORKFLOW_STATE = mapOf(
            "completed" to "COMPLETED", "aborted" to "ABORTED", "errored" to "ERRORED", "running" to "RUNNING", "stopped" to "STOPPED",
        )

        fun mapWorkflowState(status: String): String = STATUS_TO_WORKFLOW_STATE[status] ?: status.uppercase(java.util.Locale.ROOT)
    }

    fun run(fixture: Fixture): FixtureResult = try {
        runExecutionFixture(fixture)
    } catch (e: Exception) {
        FixtureResult(false, "Exception: ${e.message}")
    }

    private fun str(v: JsonElement): String = JsValues.stringOf(v)

    private fun runExecutionFixture(fixture: Fixture): FixtureResult {
        // Validate first, fail fast (runner.ts:130).
        val v = Validator.validate(fixture.workflow)
        if (!v.valid) return FixtureResult(false, "Validation failed: ${v.errorCode}")

        val store = newStore()
        val clock = FakeClock(START_MS)
        val engine = engines.create(store, clock)
        engine.harnessInitialProperties = fixture.setup?.initialProperties?.mapValues { str(it.value) }

        val instanceId = engine.createInstance(
            fixture.workflow,
            fixture.setup?.startingParameters?.mapValues { str(it.value) } ?: emptyMap(),
        )
        engine.pumpUntilQuiet()

        fixture.userActions.forEachIndexed { i, ua ->
            val outcome = engine.submit(instanceId, ua.stepOid, ua.toEngine(), i)
            if (outcome is SubmitOutcome.Rejected) {
                // The reference's submitUserAction throws here; runFixture reports it as an exception.
                return FixtureResult(false, "Exception: ${outcome.message}")
            }
            engine.pumpUntilQuiet()
        }

        val spec = SpecJson.parseElement(fixture.workflow)

        fixture.expected.executionTrace?.let { expected ->
            val rows = store.transaction { trace(instanceId) }.sortedBy { it.id }
            val actual = assembleReferenceTrace(rows, spec)
            compareTrace(expected, actual)?.let { return FixtureResult(false, "Trace mismatch: $it") }
        }

        val row = engine.instance(instanceId)!!

        fixture.expected.workflowState?.let { expectedState ->
            val actualState = mapWorkflowState(row.status)
            if (actualState != expectedState) {
                return FixtureResult(false, "Workflow state: expected \"$expectedState\", got \"$actualState\"")
            }
        }

        fixture.expected.finalProperties?.let { expected ->
            compareProperties(expected.mapValues { str(it.value) }, engine.properties(instanceId))
                ?.let { return FixtureResult(false, "Property mismatch: $it") }
        }

        return FixtureResult(true)
    }

    private fun FixtureUserAction.toEngine() = UserAction(
        action = action, formValues = formValues, buttonOutput = buttonOutput,
        failureMode = failureMode, error = error,
    )
}
