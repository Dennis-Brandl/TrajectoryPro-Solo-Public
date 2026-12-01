package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** One-shot SCRIPT output-to-property rules (D.3.3, step-handlers.ts commitScriptOutputs). */
class ScriptStepTest {
    private val store = InMemoryEngineStore()
    private val engine = MissionEngine(store, FakeClock(1_767_225_600_000L), GraalScriptRunner(), zone = ZoneOffset.UTC)

    private fun run(scriptStepExtra: String): String {
        val step = """{"local_id":"sc","oid":"sc","step_type":"SCRIPT","version":"1.0.0","last_modified_date":"2026-01-01",$scriptStepExtra}"""
        fun plain(oid: String, type: String) =
            """{"local_id":"$oid","oid":"$oid","step_type":"$type","version":"1.0.0","last_modified_date":"2026-01-01"}"""
        val spec = Json.parseToJsonElement(
            """{"local_id":"wf","oid":"wf-script","version":"1.0.0","last_modified_date":"2026-01-01",""" +
                """"steps":[${plain("s1", "START")},$step,${plain("e1", "END")}],""" +
                """"connections":[{"from_step_id":"s1","to_step_id":"sc"},{"from_step_id":"sc","to_step_id":"e1"}]}""",
        )
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        return id
    }

    @Test
    fun specIdsWithTargetWriteTargetsAndUndefinedWritesEmptyString() {
        val id = run(
            """"script_config":{"source":"output.a = 1; output.b = undefined; output.c = 'x';"},""" +
                """"output_parameter_specifications":[{"id":"a","target":"T.A"},{"id":"b","target":"T.B"},{"id":"missing","target":"T.M"},{"id":"c"}]""",
        )
        assertEquals("completed", engine.instance(id)!!.status)
        val props = engine.properties(id)
        assertEquals("1", props["T.A"])
        assertEquals("", props["T.B"])
        assertFalse("T.M" in props, "a spec id the script never set writes nothing")
        assertFalse("c" in props, "a spec without target writes nothing and the key is never a property")
        // The step snapshot records outputs keyed by spec id, read back from the store.
        val h = store.transaction { history(id) }!!
        val out = (h.stepParams!!["sc"] as JsonObject)["outputParameters"] as JsonObject
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive("1"), "b" to JsonPrimitive(""))), out)
    }

    @Test
    fun withoutSpecsEveryNonNullKeyIsWrittenAsDottedProperty() {
        val id = run(""""script_config":{"source":"output['Foo.Bar'] = 'v'; output.n = undefined; output.k = 2.5;"}""")
        assertEquals("completed", engine.instance(id)!!.status)
        val props = engine.properties(id)
        assertEquals("v", props["Foo.Bar"])
        assertEquals("2.5", props["k"])
        assertFalse("n" in props, "an undefined key is not written when there are no specs")
    }

    @Test
    fun inputsComeFromTheActivationSnapshot() {
        val id = run(
            """"input_parameter_specifications":[{"id":"inA","default_value":"hi"}],""" +
                """"script_config":{"source":"output.r = inA + '!';"},"output_parameter_specifications":[{"id":"r","target":"R.V"}]""",
        )
        assertEquals("hi!", engine.properties(id)["R.V"])
    }

    @Test
    fun emptySourceIsASuccessfulNoOp() {
        val id = run(""""script_config":{"source":""},"output_parameter_specifications":[{"id":"r","target":"R.V"}]""")
        assertEquals("completed", engine.instance(id)!!.status)
        assertFalse("R.V" in engine.properties(id))
    }

    @Test
    fun scriptFailureErrorsTheStepAndInstance() {
        val id = run(""""script_config":{"source":"output.a = 'before'; throw new Error('boom');"},"output_parameter_specifications":[{"id":"a","target":"T.A"}]""")
        assertEquals("errored", engine.instance(id)!!.status)
        val row = store.transaction { steps(id) }.single { it.stepOid == "sc" }
        assertEquals(StepState.ERRORED, row.state)
        assertEquals("Error: boom", row.error)
        assertFalse("T.A" in engine.properties(id), "a failed script commits nothing")
        val last = store.transaction { trace(id) }.last { it.stepOid == "sc" }
        assertEquals("ERRORED", last.state)
        assertEquals("Error: boom", last.error)
    }

    private fun repeatSource(repeat: String) =
        """"script_config":{"source":"output.r = 'ran';","repeat":$repeat},"output_parameter_specifications":[{"id":"r","target":"R.V"}]"""

    @Test
    fun repeatNullOrArrayIsRejectedByValidationNotRunOneShot() {
        // The start-time validator (INVALID_SCRIPT_REPEAT) rejects a non-object `repeat`, so the
        // runtime D.3.4 test (non-null, non-array object) only ever sees an object or an absent key.
        for (repeat in listOf("null", "[]")) {
            val id = run(repeatSource(repeat))
            assertEquals("errored", engine.instance(id)!!.status, "repeat=$repeat")
            assertFalse("R.V" in engine.properties(id), "repeat=$repeat")
        }
    }
}
