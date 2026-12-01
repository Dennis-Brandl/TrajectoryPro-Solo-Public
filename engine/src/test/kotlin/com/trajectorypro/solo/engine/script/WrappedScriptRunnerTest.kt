package com.trajectorypro.solo.engine.script

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WrappedScriptRunnerTest {
    private class Fake(var outcome: EvalOutcome = EvalOutcome.Text("{}")) : WrappedScriptRunner() {
        var calls = 0
        var lastData: Map<String, String> = emptyMap()
        var lastWrapper = ""
        override fun evaluate(wrapper: String, data: Map<String, String>): EvalOutcome {
            calls++; lastWrapper = wrapper; lastData = data; return outcome
        }
    }

    private fun text(s: String) = Fake(EvalOutcome.Text(s))
    private val none = LinkedHashMap<String, String>()
    private fun fail(m: String) = ScriptResult.Failed(m)

    @Test fun emptySourceShortCircuits() {
        val f = Fake()
        assertEquals(ScriptResult.Ok(emptyMap<String, String?>()), f.runOneShot("", none, null))
        assertEquals(ScriptResult.Ok(RepeatingRun(true, "{}", emptyMap())), f.runRepeating("", none, null, ""))
        assertEquals(ScriptResult.Ok(RepeatingRun(true, "{\"a\":1}", emptyMap())), f.runRepeating("", none, null, "{\"a\":1}"))
        assertEquals(ScriptResult.Ok(true), f.runGate("", none))
        assertEquals(0, f.calls)
    }

    @Test fun dataConstruction() {
        val f = text("{\"output\":{}}")
        f.runOneShot("x", linkedMapOf("a" to "1", "b" to "q\"r"), listOf("k"))
        assertEquals("[\"a\",\"b\"]", f.lastData["__names"])
        assertEquals("[\"1\",\"q\\\"r\"]", f.lastData["__argv"])
        assertEquals("[\"k\"]", f.lastData["__outKeys"])
        assertEquals("x", f.lastData["__src"])
        assertEquals(ScriptWrappers.ONE_SHOT, f.lastWrapper)
        f.runOneShot("x", none, emptyList())
        assertEquals("null", f.lastData["__outKeys"])
    }

    @Test fun oneShotEnvelope() {
        assertEquals(
            ScriptResult.Ok(mapOf("a" to "1", "b" to null)),
            text("{\"output\":{\"a\":\"1\",\"b\":null}}").runOneShot("x", none, null),
        )
        assertEquals(fail("Error: boom"), text("{\"error\":\"Error: boom\"}").runOneShot("x", none, null))
        val t = ScriptMessages.TIMEOUT_PREFIX + "5ms"
        assertEquals(fail(t), Fake(EvalOutcome.Failed(t)).runOneShot("x", none, null))
    }

    @Test fun malformedEnvelopesAreUnreadable() {
        val bad = listOf(
            "nope", "[]", "{\"error\":1}", "{\"done\":\"true\"}", "{\"open\":1}", "{\"stateJson\":5}",
            "{\"output\":[]}", "{\"output\":{\"a\":1}}",
        )
        for (b in bad) {
            assertEquals(fail(ScriptMessages.RESULT_UNREADABLE), text(b).runOneShot("x", none, null), b)
        }
        assertEquals(fail(ScriptMessages.RESULT_UNREADABLE), text("{}").runGate("x", none))
    }

    @Test fun gateEnvelope() {
        assertEquals(ScriptResult.Ok(false), text("{\"open\":false}").runGate("x", none))
        assertEquals(fail("e"), text("{\"error\":\"e\"}").runGate("x", none))
    }

    @Test fun repeatingAssembly() {
        val f = text("{\"done\":true,\"stateJson\":\"{\\\"n\\\":1}\",\"output\":{\"o\":\"v\"}}")
        assertEquals(ScriptResult.Ok(RepeatingRun(true, "{\"n\":1}", mapOf("o" to "v"))), f.runRepeating("x", none, null, ""))
        assertEquals("", f.lastData["__stateIn"])
        assertEquals(ScriptWrappers.REPEATING, f.lastWrapper)
        assertEquals(
            ScriptResult.Ok(RepeatingRun(false, null, emptyMap())),
            text("{\"done\":false,\"stateJson\":null,\"output\":{}}").runRepeating("x", none, null, "{}"),
        )
    }

    @Test fun capsAreUtf8Bytes() {
        val big = "€".repeat(30000) // 90000 bytes, 30000 chars
        assertEquals(
            fail(ScriptMessages.STATE_TOO_BIG),
            text("{\"done\":false,\"stateJson\":\"$big\",\"output\":{}}").runRepeating("x", none, null, ""),
        )
        assertEquals(
            fail(ScriptMessages.OUTPUT_TOO_BIG),
            text("{\"done\":false,\"stateJson\":null,\"output\":{\"s\":\"$big\"}}").runRepeating("x", none, null, ""),
        )
        val small = "a".repeat(1000)
        val r = text("{\"done\":false,\"stateJson\":\"$small\",\"output\":{}}").runRepeating("x", none, null, "")
        assertEquals(true, r is ScriptResult.Ok)
    }
}
