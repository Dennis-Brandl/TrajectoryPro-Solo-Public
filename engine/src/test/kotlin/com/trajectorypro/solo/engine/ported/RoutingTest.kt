package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/routing.test.ts (getRoutedConnections' four branches, WAIT ALL joins
 * and the pre-activation sweep, WAIT ANY re-entry, generic cycle re-entry). Same scenarios, same
 * assertions, including "I1" (a WAIT ALL discovered satisfied by the sweep, built on a sync
 * Send/Receive resource; ported with Task 11).
 */
class RoutingTest {
    private val store = InMemoryEngineStore()
    private val engine = MissionEngine(store, FakeClock(1_767_225_600_000L), GraalScriptRunner(), zone = ZoneOffset.UTC)

    private fun step(oid: String, type: String, extra: String = ""): String =
        """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"}}"""

    private fun conn(from: String, to: String, extra: String = ""): String =
        """{"from_step_id":"$from","to_step_id":"$to"${if (extra.isEmpty()) "" else ",$extra"}}"""

    private fun spec(oid: String, steps: List<String>, conns: List<String>, extra: String = ""): JsonElement =
        Json.parseToJsonElement(
            """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01"${if (extra.isEmpty()) "" else ",$extra"},""" +
                """"steps":[${steps.joinToString(",")}],"connections":[${conns.joinToString(",")}]}""",
        )

    private fun start(spec: JsonElement): String {
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        return id
    }

    private fun press(id: String, step: String, button: String, index: Int) {
        val r = engine.submit(id, step, UserAction("button_press", buttonOutput = button), index)
        assertEquals(SubmitOutcome.Accepted, r)
    }

    private fun stepState(id: String, oid: String): String? = store.transaction { steps(id) }.firstOrNull { it.stepOid == oid }?.state
    private fun traceOf(id: String): List<Triple<String?, String, Int?>> =
        store.transaction { trace(id) }.sortedBy { it.orderIndex }.map { Triple(it.stepOid, it.state, it.afterAction) }
    private fun status(id: String) = engine.instance(id)!!.status

    private fun scriptStep(oid: String, target: String) = step(
        oid, "SCRIPT",
        """"script_config":{"source":"output.done = '$oid';"},"output_parameter_specifications":[{"id":"done","target":"$target"}]""",
    )

    private val yesNoCfg = """"yes_no_config":{"yes_value":"true","no_value":"false"}"""

    // ── YES_NO routing: source_handle_id ──

    private val yesNoHandle = spec(
        "wf-yn-handle",
        listOf(step("s1", "START"), step("yn", "YES_NO", yesNoCfg), step("end-yes", "END"), step("end-no", "END")),
        listOf(conn("s1", "yn"), conn("yn", "end-yes", """"source_handle_id":"true""""), conn("yn", "end-no", """"source_handle_id":"false"""")),
    )

    @Test
    fun `YES_NO routes via source_handle_id - yes branch`() {
        val id = start(yesNoHandle)
        press(id, "yn", "true", 0)
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "end-yes"))
        assertNull(stepState(id, "end-no"))
    }

    @Test
    fun `YES_NO routes via source_handle_id - no branch`() {
        val id = start(yesNoHandle)
        press(id, "yn", "false", 0)
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "end-no"))
    }

    // ── YES_NO routing: legacy condition "True"/"False" ──

    @Test
    fun `YES_NO routes via legacy condition True-False with button_output true`() {
        val id = start(spec(
            "wf-yn-legacy",
            listOf(step("s1", "START"), step("yn", "YES_NO", yesNoCfg), step("end-yes", "END"), step("end-no", "END")),
            listOf(conn("s1", "yn"), conn("yn", "end-yes", """"condition":"True""""), conn("yn", "end-no", """"condition":"False"""")),
        ))
        press(id, "yn", "true", 0)
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "end-yes"))
        assertTrue(traceOf(id).contains(Triple<String?, String, Int?>("yn", "COMPLETED", 0)))
    }

    // ── SELECT 1 routing: connection_id, property input ──

    @Test
    fun `SELECT 1 routes by connection_id, reading a property input`() {
        val sel = step(
            "sel", "SELECT_1",
            """"select1_config":{"input_name":"Status.Value","input_value_type":"property","options":[""" +
                """{"id":"opt-open","label":"Open","operator":"==","value":"open","value_type":"literal","is_default":false},""" +
                """{"id":"opt-closed","label":"Closed","operator":"==","value":"closed","value_type":"literal","is_default":false}]}""",
        )
        val id = start(spec(
            "wf-select1",
            listOf(step("s1", "START"), sel, step("end-open", "END"), step("end-closed", "END")),
            listOf(conn("s1", "sel"), conn("sel", "end-open", """"connection_id":"opt-open""""), conn("sel", "end-closed", """"connection_id":"opt-closed"""")),
            """"value_property_specifications":[{"name":"Status","entries":[{"name":"Value","value":"closed"}]}]""",
        ))
        assertEquals("completed", status(id))
        assertNull(stepState(id, "end-open"))
        assertEquals("COMPLETED", stepState(id, "end-closed"))
    }

    // ── PARALLEL fan-out -> WAIT ALL (3-in), pre-activation path ──

    @Test
    fun `PARALLEL fan-out (3 branches) joins at WAIT ALL exactly once, satisfied on first arrival`() {
        val id = start(spec(
            "wf-wait-all-3",
            listOf(step("s1", "START"), step("p1", "PARALLEL"), scriptStep("b1", "Result.B1"), scriptStep("b2", "Result.B2"),
                scriptStep("b3", "Result.B3"), step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "b1"), conn("p1", "b2"), conn("p1", "b3"),
                conn("b1", "wa"), conn("b2", "wa"), conn("b3", "wa"), conn("wa", "e1")),
        ))
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "wa"))
        assertEquals(listOf(Triple<String?, String, Int?>("wa", "COMPLETED", null)), traceOf(id).filter { it.first == "wa" })
        for (b in listOf("b1", "b2", "b3")) assertEquals("COMPLETED", stepState(id, b))
        assertEquals("COMPLETED", stepState(id, "e1"))
    }

    // ── I2a: first-arrival seeding, staggered branch lengths ──

    @Test
    fun `I2a a WAIT ALL first touched via direct arrival parks EXECUTING then joins on the later arrival`() {
        val id = start(spec(
            "wf-wait-all-staggered",
            listOf(step("s1", "START"), step("p1", "PARALLEL"), scriptStep("a", "Result.A"), step("c1", "MATH"), step("c2", "MATH"),
                scriptStep("b", "Result.B"), step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "a"), conn("p1", "c1"), conn("c1", "c2"), conn("c2", "b"),
                conn("a", "wa"), conn("b", "wa"), conn("wa", "e1")),
        ))
        assertEquals("completed", status(id))
        val trace = traceOf(id)
        assertEquals(
            listOf(Triple<String?, String, Int?>("wa", "EXECUTING", null), Triple<String?, String, Int?>("wa", "COMPLETED", null)),
            trace.filter { it.first == "wa" },
        )
        val waExec = trace.indexOfFirst { it.first == "wa" && it.second == "EXECUTING" }
        val aDone = trace.indexOfFirst { it.first == "a" && it.second == "COMPLETED" }
        val c1Done = trace.indexOfFirst { it.first == "c1" && it.second == "COMPLETED" }
        val bDone = trace.indexOfFirst { it.first == "b" && it.second == "COMPLETED" }
        assertEquals(aDone + 1, c1Done)
        assertEquals(c1Done + 1, waExec)
        assertTrue(bDone > waExec)
        assertEquals("COMPLETED", stepState(id, "wa"))
    }

    // ── I2b: first-arrival seeds an already-COMPLETED predecessor via priorCompleted ──

    @Test
    fun `I2b WAIT ALL first-arrival seeds an already-COMPLETED predecessor via priorCompleted`() {
        val q = step(
            "q", "SELECT_1",
            """"select1_config":{"options":[{"id":"q-elsewhere","label":"Q","operator":"==","value":"","value_type":"literal","is_default":true}]}""",
        )
        val id = start(spec(
            "wf-wait-all-prior-completed",
            listOf(step("s1", "START"), q, step("p1", "PARALLEL"), step("p", "MATH"), step("c1", "MATH"), step("c2", "MATH"),
                scriptStep("r", "Result.R"), step("qsink", "MATH"), step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "q"), conn("s1", "p1"), conn("q", "qsink", """"connection_id":"q-elsewhere""""), conn("q", "wa"),
                conn("p1", "p"), conn("p", "wa"), conn("p", "c1"), conn("c1", "c2"), conn("c2", "r"), conn("r", "wa"), conn("wa", "e1")),
        ))
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "q"))
        assertEquals("COMPLETED", stepState(id, "qsink"))
        assertEquals("COMPLETED", stepState(id, "wa"))
        val trace = traceOf(id)
        assertEquals(
            listOf(Triple<String?, String, Int?>("wa", "EXECUTING", null), Triple<String?, String, Int?>("wa", "COMPLETED", null)),
            trace.filter { it.first == "wa" },
        )
        val waExec = trace.indexOfFirst { it.first == "wa" && it.second == "EXECUTING" }
        val pDone = trace.indexOfFirst { it.first == "p" && it.second == "COMPLETED" }
        val rDone = trace.indexOfFirst { it.first == "r" && it.second == "COMPLETED" }
        assertEquals(pDone + 1, waExec)
        assertTrue(rDone > waExec)
        assertEquals("COMPLETED", stepState(id, "e1"))
    }

    // ── WAIT ANY re-entry ──

    @Test
    fun `WAIT ANY auto-completes on arrival and re-fires its downstream on a second arrival`() {
        val id = start(spec(
            "wf-wait-any",
            listOf(step("s1", "START"), step("m1", "MATH"), step("wany", "WAIT ANY"), step("gate", "YES_NO", yesNoCfg), step("e1", "END")),
            listOf(conn("s1", "m1"), conn("m1", "wany"), conn("wany", "gate"),
                conn("gate", "e1", """"source_handle_id":"true""""), conn("gate", "m1", """"source_handle_id":"false"""")),
        ))
        assertEquals("WAITING_USER", stepState(id, "gate"))
        press(id, "gate", "false", 0)
        assertEquals("WAITING_USER", stepState(id, "gate"))
        assertEquals("running", status(id))
        val trace = traceOf(id)
        assertEquals(2, trace.count { it.first == "wany" && it.second == "COMPLETED" })
        assertEquals(2, trace.count { it.first == "gate" && it.second == "EXECUTING" })
        press(id, "gate", "true", 1)
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "e1"))
    }

    // ── Generic cycle re-entry ──

    @Test
    fun `cycle re-entry resets a COMPLETED step (and a parked step) back through the loop`() {
        val id = start(spec(
            "wf-cycle",
            listOf(step("s1", "START"), step("m1", "MATH"), step("gate", "YES_NO", yesNoCfg), step("e1", "END")),
            listOf(conn("s1", "m1"), conn("m1", "gate"),
                conn("gate", "e1", """"source_handle_id":"true""""), conn("gate", "m1", """"source_handle_id":"false"""")),
        ))
        assertEquals("WAITING_USER", stepState(id, "gate"))
        press(id, "gate", "false", 0)
        assertEquals("WAITING_USER", stepState(id, "gate"))
        assertEquals("COMPLETED", stepState(id, "m1"))
        val trace = traceOf(id)
        assertEquals(2, trace.count { it.first == "m1" && it.second == "COMPLETED" })
        assertEquals(2, trace.count { it.first == "gate" && it.second == "EXECUTING" })
        assertEquals("running", status(id))
        press(id, "gate", "true", 1)
        assertEquals("completed", status(id))
        assertEquals("COMPLETED", stepState(id, "e1"))
    }

    // ── I1: a WAIT ALL discovered already-satisfied BY THE SWEEP still records EXECUTING before COMPLETED ──
    // y sends on Chan, z receives: whichever is activated first blocks, the second's attempt matches
    // synchronously and grants the first, so both complete inside the resumeGrantedSteps cascade and
    // the FIRST sweep sees both COMPLETED. Neither routes to wa directly (single default SELECT 1 option).

    @Test
    fun `I1 - a WAIT ALL discovered already-satisfied by the pre-activation sweep still records EXECUTING before COMPLETED`() {
        fun sel(optId: String) = """"select1_config":{"options":[{"id":"$optId","label":"X","operator":"==","value":"","value_type":"literal","is_default":true}]}"""
        val id = start(spec(
            "wf-wait-all-sweep-satisfied",
            listOf(
                step("s1", "START"),
                step("y", "SELECT_1", """"resource_command_specifications":[{"command_type":"Send","resource_name":"Chan"}],${sel("y-elsewhere")}"""),
                step("z", "SELECT_1", """"resource_command_specifications":[{"command_type":"Receive","resource_name":"Chan","target":"Result.Z"}],${sel("z-elsewhere")}"""),
                step("ysink", "MATH"), step("zsink", "MATH"), step("wa", "WAIT ALL"), step("e1", "END"),
            ),
            listOf(
                conn("s1", "y"), conn("s1", "z"),
                conn("y", "ysink", """"connection_id":"y-elsewhere""""), conn("y", "wa"),
                conn("z", "zsink", """"connection_id":"z-elsewhere""""), conn("z", "wa"),
                conn("wa", "e1"),
            ),
            """"resource_property_specifications":[{"name":"Chan","resource_type":"sync"}]""",
        ))
        assertEquals("completed", status(id))
        for (oid in listOf("y", "z", "ysink", "zsink", "wa", "e1")) assertEquals("COMPLETED", stepState(id, oid), oid)
        assertEquals(
            listOf(Triple<String?, String, Int?>("wa", "EXECUTING", null), Triple<String?, String, Int?>("wa", "COMPLETED", null)),
            traceOf(id).filter { it.first == "wa" },
        )
    }
}
