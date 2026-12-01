package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.core.settleTerminal
import com.trajectorypro.solo.engine.store.HistoryRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/history.test.ts (E.6, C.3.8 trace merge): the runtime_history row a
 * terminal settle writes. The fixed fake clock is the reference's `now: () => FIXED`; the runtime
 * label is the engine-minted one (the reference seeds a custom label — here the frozen copy is
 * compared against the instance row's own).
 *
 * Not ported (standalone has no user accounts; HistoryRow has no started_by columns): "history
 * records the starting user", "history falls back to created_by", "no starter leaves nulls".
 * Work-center provenance columns do not exist in Solo and are not asserted.
 */
internal class HistoryTest : ControlTestBase() {

    private fun history(id: String): HistoryRow? = store.transaction { history(id) }
    private fun j(s: String) = Json.parseToJsonElement(s)

    private fun histSpec(oid: String, extra: String = "") = spec(oid,
        listOf(
            step("start", "START"),
            step("calc", "SCRIPT", """"script_config":{"source":"output.Sum = Text + '!';"},"input_parameter_specifications":[{"id":"Text","default_value":"Greeting.Text","value_type":"property"}],"output_parameter_specifications":[{"id":"Sum","target":"Result.Sum"}]"""),
            step("end", "END"),
        ),
        chain("start", "calc", "end"),
        """"value_property_specifications":[{"name":"Greeting","entries":[{"name":"Text","value":"hi"}]}]${if (extra.isEmpty()) "" else ",$extra"}""")

    @Test
    fun completedInstanceHistoryRowWithFullExactTracePropertiesStepParamsAndProvenance() {
        val id = start(histSpec("wf-hist-1"))
        val after = inst(id)
        assertEquals("completed", after.status)
        val h = history(id)!!
        val t = clock.nowMs
        assertEquals(
            j("""[{"step_oid":"start","state":"COMPLETED","order":1,"timestamp":$t},{"step_oid":"calc","state":"COMPLETED","order":2,"timestamp":$t},{"step_oid":"end","state":"COMPLETED","order":3,"timestamp":$t}]"""),
            h.trace,
        )
        val first = h.trace[0] as JsonObject
        assertFalse("after_action" in first)
        assertFalse("error" in first)

        assertEquals(after.propertyStore, h.properties)
        assertEquals(j("""{"Greeting.Text":"hi","Result.Sum":"hi!"}"""), h.properties)
        assertEquals(after.engineState["stepSnapshots"], h.stepParams)
        assertEquals(j("""{"inputParameters":{"Text":"hi"},"outputParameters":{"Sum":"hi!"}}"""), h.stepParams!!["calc"])

        assertEquals(id, h.instanceId)
        assertEquals(after.runtimeNumber, h.runtimeNumber)
        assertEquals(after.masterName, h.masterName)
        assertEquals("wf-hist-1", h.masterOid)
        assertEquals("1.0.0", h.masterVersion)
        assertEquals(after.masterState, h.masterState)
        assertEquals("completed", h.finalState)
        assertEquals(after.startedAt, h.startedAt)
        assertEquals(t, h.finishedAt)
    }

    @Test
    fun freezesRuntimeLabelIntoRuntimeHistory() {
        val id = start(histSpec("wf-hist-label"))
        val after = inst(id)
        assertEquals("completed", after.status)
        assertEquals(after.runtimeLabel, history(id)!!.runtimeLabel)
    }

    @Test
    fun settlingAnAlreadyTerminalInstanceASecondTimeWritesNoAdditionalHistoryRow() {
        val id = start(histSpec("wf-hist-idem"))
        val before = history(id)!!
        inContext(id) { settleTerminal(this, InstanceStatus.COMPLETED, InstanceStatus.COMPLETED) }
        val after = history(id)!!
        assertEquals(before.id, after.id)
        assertEquals(before, after)
    }

    @Test
    fun abortFromQueuedHistoryRowHasEmptyTraceAndNullStartedAt() {
        val id = engine.createInstance(histSpec("wf-hist-abortq"), emptyMap())
        accepted(engine.abort(id))
        pump()
        val after = inst(id)
        assertEquals("aborted", after.status)
        assertNull(after.startedAt)
        val h = history(id)!!
        assertEquals(JsonArray(emptyList()), h.trace)
        assertNull(h.startedAt)
        assertEquals("aborted", h.finalState)
        assertEquals(clock.nowMs, h.finishedAt)
    }

    @Test
    fun parentTracesDuringAStillActiveChildHistoryTraceIsTheMergedOrder() {
        val id = start(spec("wf-hist-merge",
            listOf(
                step("s1", "START"), step("p1", "PARALLEL"), step("sibling", "USER_INTERACTION"), step("sib-tail", "MATH"),
                stepL("ChildRef", "proxy", "WORKFLOW PROXY"), step("wa", "WAIT ALL"), step("end", "END"),
            ),
            listOf(conn("s1", "p1"), conn("p1", "sibling"), conn("p1", "proxy"), conn("sibling", "sib-tail"), conn("sib-tail", "wa"), conn("proxy", "wa"), conn("wa", "end")),
            children(childSpec("ChildRef", "child-hist-merge",
                listOf(step("c-start", "START"), step("c-wait", "USER_INTERACTION"), step("c-end", "END")),
                listOf(edge("c-start", "c-wait"), edge("c-wait", "c-end"))))))
        submit(id, "sibling", UserAction("submit"), 0); pump()
        submit(id, "c-wait", UserAction("submit"), 1); pump()
        assertEquals("completed", status(id))

        val merged = history(id)!!.trace.map { e -> (e as JsonObject).let { (it["step_oid"] as JsonPrimitive).content to (it["state"] as JsonPrimitive).content } }
        assertEquals(
            listOf(
                "s1" to "COMPLETED", "p1" to "COMPLETED", "sibling" to "EXECUTING", "proxy" to "EXECUTING", "sibling" to "COMPLETED",
                "sib-tail" to "COMPLETED", "wa" to "EXECUTING", "c-start" to "COMPLETED", "c-wait" to "EXECUTING", "c-wait" to "COMPLETED",
                "c-end" to "COMPLETED", "proxy" to "COMPLETED", "wa" to "COMPLETED", "end" to "COMPLETED",
            ),
            merged,
        )
        val raw = trace(id).map { it.first to it.second }
        assertNotEquals(merged, raw)
        assertEquals(
            j("""{"s1":"s1","p1":"p1","sibling":"sibling","sib-tail":"sib-tail","proxy":"ChildRef","wa":"wa","end":"end","c-start":"c-start","c-wait":"c-wait","c-end":"c-end"}"""),
            history(id)!!.stepNames,
        )
    }

    @Test
    fun historyRecordsTheWorkflowOutputsAndTheCreatingRuntime() {
        val id = engine.createInstance(histSpec("wf-hist-out", """"output_parameter_specifications":[{"id":"Sum","target":"Result.Sum"}]"""), emptyMap())
        store.transaction {
            updateInstance(instance(id)!!.copy(createdByInstanceId = "22222222-2222-2222-2222-222222222222", createdByLabel = "Line 0/RW-9"))
        }
        pump()
        val h = history(id)!!
        assertEquals(j("""[{"name":"Sum","value":"hi!"}]"""), h.outputs)
        assertEquals("22222222-2222-2222-2222-222222222222", h.createdByInstanceId)
        assertEquals("Line 0/RW-9", h.createdByLabel)
    }

    @Test
    fun aScheduledRunThatCompletesWritesScheduleLabelIntoRuntimeHistory() {
        val id = engine.createInstance(histSpec("wf-hist-sched"), emptyMap())
        store.transaction { updateInstance(instance(id)!!.copy(triggeredBy = "schedule", scheduleLabel = "RS-12")) }
        pump()
        assertEquals("completed", status(id))
        assertEquals("RS-12", history(id)!!.scheduleLabel)
    }

    @Test
    fun aManualRunLeavesRuntimeHistoryScheduleLabelNull() {
        val id = start(histSpec("wf-hist-nosched"))
        assertNull(history(id)!!.scheduleLabel)
    }
}
