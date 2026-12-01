package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.GateMode
import com.trajectorypro.solo.engine.core.formatDuration
import com.trajectorypro.solo.engine.core.gateCycleSeconds
import com.trajectorypro.solo.engine.core.gateDeadline
import com.trajectorypro.solo.engine.core.gateExpired
import com.trajectorypro.solo.engine.core.gateMode
import com.trajectorypro.solo.engine.core.gateUsesBindings
import com.trajectorypro.solo.engine.core.nextGateWake
import com.trajectorypro.solo.engine.core.nextScriptWake
import com.trajectorypro.solo.engine.core.scriptCycleSeconds
import com.trajectorypro.solo.engine.core.scriptExpired
import com.trajectorypro.solo.engine.core.scriptLimitDeadline
import com.trajectorypro.solo.engine.core.scriptOnTimeLimit
import com.trajectorypro.solo.engine.spec.MasterWorkflowStep
import com.trajectorypro.solo.engine.spec.SpecJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/gate-timer.test.ts plus the helper cases of step-handlers.test.ts
 * (`gateCycleSeconds`, repeat timing helpers). The step is decoded through the real spec model and
 * given its `raw` source object, as the engine sees it.
 */
internal class GateTimingHelpersTest {

    private fun decode(json: String): MasterWorkflowStep {
        val spec = SpecJson.parse(
            """{"local_id":"wf","oid":"wf","version":"1.0.0","last_modified_date":"2026-01-01","steps":[$json],"connections":[]}""",
        )
        return spec.steps.single()
    }

    private fun gate(config: String? = null) = decode(
        """{"local_id":"g","oid":"g","step_type":"GATE","version":"1.0.0","last_modified_date":"2026-01-01"${config?.let { ""","gate_config":$it""" } ?: ""}}""",
    )

    private fun repeating(repeat: String) = decode(
        """{"local_id":"sc","oid":"sc","step_type":"SCRIPT","version":"1.0.0","last_modified_date":"2026-01-01","script_config":{"source":"return false;","repeat":$repeat}}""",
    )

    @Test
    fun modeDefaultsToConditionAndIgnoresUnknownValues() {
        assertEquals(GateMode.CONDITION, gateMode(gate("{}")))
        assertEquals(GateMode.CONDITION, gateMode(gate("""{"mode":"bogus"}""")))
        assertEquals(GateMode.TIMER, gateMode(gate("""{"mode":"timer"}""")))
        assertEquals(GateMode.CONDITION_OR_TIMER, gateMode(gate("""{"mode":"condition_or_timer"}""")))
    }

    @Test
    fun deadlineIsStartedAtPlusDelayForTimedModesOnly() {
        assertEquals(at(240), gateDeadline(gate("""{"mode":"timer","delay_seconds":240}"""), T0))
        assertEquals(at(7), gateDeadline(gate("""{"mode":"condition_or_timer","delay_seconds":7}"""), T0))
        assertNull(gateDeadline(gate("""{"delay_seconds":240}"""), T0))
        assertNull(gateDeadline(gate("""{"mode":"timer","delay_seconds":240}"""), null))
    }

    @Test
    fun expiredAtOrAfterTheDeadlineNeverForAConditionGate() {
        val g = gate("""{"mode":"timer","delay_seconds":240}""")
        assertFalse(gateExpired(g, at(239), T0))
        assertTrue(gateExpired(g, at(240), T0))
        assertFalse(gateExpired(gate("""{"cycle_seconds":1}"""), at(10_000), T0))
        // A timed gate with no computable deadline counts as expired (never a wake-now loop).
        assertTrue(gateExpired(gate("""{"mode":"timer"}"""), T0, T0))
    }

    @Test
    fun nextWakeTimerDeadlineConditionOrTimerMinOfCycleAndDeadlineConditionCycle() {
        assertEquals(at(240), nextGateWake(gate("""{"mode":"timer","delay_seconds":240}"""), at(10), T0))
        val cot = gate("""{"mode":"condition_or_timer","delay_seconds":7,"cycle_seconds":5}""")
        assertEquals(at(5), nextGateWake(cot, T0, T0))
        assertEquals(at(7), nextGateWake(cot, at(5), T0))
        assertEquals(at(2), nextGateWake(gate("""{"cycle_seconds":2}"""), T0, T0))
    }

    @Test
    fun aTimerGateNeverUsesItsBindings() {
        val bindings = """"action_property_bindings":[{"parameter_id":"p","property":"P.V"}]"""
        assertTrue(gateUsesBindings(gate("{$bindings}")))
        assertTrue(gateUsesBindings(gate("""{"mode":"condition_or_timer","delay_seconds":9,$bindings}""")))
        assertFalse(gateUsesBindings(gate("""{"mode":"timer","delay_seconds":9,$bindings}""")))
        assertFalse(gateUsesBindings(gate("{}")))
    }

    @Test
    fun formatDurationNamesEveryNonZeroUnit() {
        assertEquals("2 h 10 min 20 s", formatDuration(7820.0))
        assertEquals("4 min", formatDuration(240.0))
        assertEquals("0 s", formatDuration(0.0))
        assertEquals("1 wk 1 d 1 h 1 min 1 s", formatDuration(694_861.0))
        assertEquals("0 s", formatDuration(-5.0))
        assertEquals("1 s", formatDuration(1.9))
    }

    @Test
    fun gateCycleSecondsDefaultsToFiveAndFloorsInvalidValuesToTheDefault() {
        assertEquals(5.0, gateCycleSeconds(gate()))
        assertEquals(2.0, gateCycleSeconds(gate("""{"cycle_seconds":2}""")))
        assertEquals(5.0, gateCycleSeconds(gate("""{"cycle_seconds":0}""")))
    }

    @Test
    fun repeatTimingHelpersCycleDefaultFiveDeadlineFromStartedAtWakeNeverPastTheDeadline() {
        val plain = repeating("{}")
        assertEquals(5.0, scriptCycleSeconds(plain))
        assertNull(scriptLimitDeadline(plain, T0))
        assertFalse(scriptExpired(plain, at(1_000_000), T0))
        assertEquals(at(8), nextScriptWake(plain, at(3), T0))
        assertEquals("error", scriptOnTimeLimit(plain))

        val limited = repeating("""{"cycle_seconds":5,"time_limit_seconds":12,"on_time_limit":"complete"}""")
        assertEquals(at(12), scriptLimitDeadline(limited, T0))
        assertEquals(at(12), nextScriptWake(limited, at(10), T0))
        assertFalse(scriptExpired(limited, at(11), T0))
        assertTrue(scriptExpired(limited, at(12), T0))
        assertEquals("complete", scriptOnTimeLimit(limited))
    }
}
