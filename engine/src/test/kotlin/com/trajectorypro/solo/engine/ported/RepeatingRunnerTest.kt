package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of the runner-level cases of MissionEngine/test/step-handlers.test.ts for repeating SCRIPT
 * (`runRepeatingScript`) and GATE (`executeGateScript`), over the real GraalScriptRunner. The
 * sandbox-hardening cases (F1/F2 timeouts, constructor escapes, rejection guards, wrapper
 * breakouts) belong to the script-graal runner suite (Tasks 4-5). The one-shot cases and
 * `handleSelect1`/`handleUserAction` were ported in Tasks 7-8.
 */
internal class RepeatingRunnerTest {
    private val runner = GraalScriptRunner()
    private fun inputs(vararg p: Pair<String, String>) = LinkedHashMap<String, String>().apply { p.forEach { put(it.first, it.second) } }

    private fun repeat(source: String, state: String = "", specs: List<String>? = null, vararg i: Pair<String, String>): ScriptResult<RepeatingRun> =
        runner.runRepeating(source, inputs(*i), specs, state)

    private fun ok(r: ScriptResult<RepeatingRun>) = (r as ScriptResult.Ok).value

    // ── gate verdicts ──

    @Test
    fun gateScriptReturnsItsVerdictTruthyOpens() {
        assertEquals(ScriptResult.Ok(true), runner.runGate("return Number(t) > 100;", inputs("t" to "150")))
        assertEquals(ScriptResult.Ok(false), runner.runGate("return Number(t) > 100;", inputs("t" to "50")))
    }

    @Test
    fun noSourceIsPassThroughTrue() {
        assertEquals(ScriptResult.Ok(true), runner.runGate("", inputs()))
    }

    @Test
    fun nonBooleanReturnCoercesByJsTruthiness() {
        assertEquals(ScriptResult.Ok(true), runner.runGate("return 'yes';", inputs()))
        assertEquals(ScriptResult.Ok(false), runner.runGate("return 0;", inputs()))
        assertEquals(ScriptResult.Ok(false), runner.runGate("/* no return */", inputs()))
    }

    @Test
    fun aThrowingGateScriptReportsFailureNotFalse() {
        val r = runner.runGate("throw new Error('boom');", inputs())
        assertTrue(r is ScriptResult.Failed)
        assertTrue((r as ScriptResult.Failed).message.contains("boom"))
    }

    // ── repeating scripts ──

    @Test
    fun stateCarriesBetweenRunsOnlyReturnTrueIsDone() {
        val src = "state.n = (state.n || 0) + 1; output.n = state.n; return state.n >= 2;"
        val first = ok(repeat(src, specs = listOf("n")))
        assertEquals(RepeatingRun(false, """{"n":1}""", mapOf("n" to "1")), first)
        val second = ok(repeat(src, state = first.stateJson!!, specs = listOf("n")))
        assertEquals(RepeatingRun(true, """{"n":2}""", mapOf("n" to "2")), second)
        assertFalse(ok(repeat("return 'yes';")).done)
        assertFalse(ok(repeat("return 1;")).done)
    }

    @Test
    fun reassigningStatePersists() {
        val r = ok(repeat("state = { reading: Number(level) }; return false;", state = """{"old":true}""", i = arrayOf("level" to "42")))
        assertEquals("""{"reading":42}""", r.stateJson)
    }

    @Test
    fun inputsAreNamedLocalsAndThePreviousStateIsReparsedEachRun() {
        val r = ok(repeat("state.n += Number(step); return false;", state = """{"n":1}""", i = arrayOf("step" to "2")))
        assertEquals("""{"n":3}""", r.stateJson)
    }

    @Test
    fun oversizedOrNonJsonStateFailsTheRun() {
        assertEquals(ScriptResult.Failed("Script state exceeds 64 KB"), repeat("state.blob = 'x'.repeat(70000); return false;"))
        assertEquals(ScriptResult.Failed("Script state is not JSON"), repeat("state.big = 10n; return false;"))
        assertEquals(ScriptResult.Failed("Script state is not JSON"), repeat("state.self = state; return false;"))
    }

    @Test
    fun aThrowFailsTheRunNoSourceIsDoneAtOnceUndefinedStateResets() {
        val boom = repeat("throw new Error('sensor offline');", state = """{"n":1}""")
        assertTrue((boom as ScriptResult.Failed).message.contains("sensor offline"))
        assertEquals(RepeatingRun(true, "{}", emptyMap()), ok(repeat("")))
        assertEquals(null, ok(repeat("state = undefined; return false;", state = """{"n":1}""")).stateJson)
    }

    @Test
    fun onlySpecIdsBecomePendingOutputs() {
        val r = ok(repeat("output.a = 1; output.b = 2; return false;", specs = listOf("a")))
        assertEquals(mapOf("a" to "1"), r.outputs)
    }

    @Test
    fun outputsOver64KbFailTheRunAndJustUnderPass() {
        assertEquals(ScriptResult.Failed("Script outputs exceed 64 KB"), repeat("output.big = 'x'.repeat(70000); return false;", state = """{"n":1}"""))
        assertTrue(repeat("output.ok = 'x'.repeat(60000); return false;") is ScriptResult.Ok)
    }
}
