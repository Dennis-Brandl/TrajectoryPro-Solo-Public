package com.trajectorypro.solo.script.graal

import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

open class GraalScriptRunnerTest {
    protected open val runner = GraalScriptRunner()

    private fun ins(vararg p: Pair<String, String>) = LinkedHashMap(mapOf(*p))

    private fun one(src: String, inputs: LinkedHashMap<String, String> = ins(), specs: List<String>? = null) =
        runner.runOneShot(src, inputs, specs)

    private fun ok(r: ScriptResult<Map<String, String?>>): Map<String, String?> {
        assertTrue(r is ScriptResult.Ok, "expected Ok but was $r")
        return (r as ScriptResult.Ok).value
    }

    private fun failMsg(r: ScriptResult<*>): String {
        assertTrue(r is ScriptResult.Failed, "expected Failed but was $r")
        return (r as ScriptResult.Failed).message
    }

    @Test fun sum() {
        assertEquals(mapOf("sum" to "5"), ok(one("output.sum = Number(a) + Number(b)", ins("a" to "2", "b" to "3"))))
    }

    @Test fun arrayToString() = assertEquals(mapOf("x" to "1,2,3"), ok(one("output.x = [1,[2,3]]")))

    @Test fun undefinedWithSpec() {
        assertEquals(mapOf("u" to null), ok(one("output.u = undefined", specs = listOf("u"))))
    }

    @Test fun unsetKeyAbsent() {
        assertEquals(emptyMap<String, String?>(), ok(one("output.q = 1", specs = listOf("u"))))
    }

    @Test fun noSpecKeyOrder() {
        val r = ok(one("output.b = 1; output.a = 2; output[5] = 3; output[1] = 4"))
        assertEquals(listOf("1", "5", "b", "a"), r.keys.toList())
    }

    @Test fun inputNamedOutputShadowed() {
        assertEquals(mapOf("k" to "1"), ok(one("output.k = 1", ins("output" to "zzz"))))
    }

    @Test fun throwsError() = assertEquals("Error: boom", failMsg(one("throw new Error('boom')")))
    @Test fun throwsNumber() = assertEquals("42", failMsg(one("throw 42")))
    @Test fun throwsUnreadable() =
        assertEquals("Script failed (its error could not be read)", failMsg(one("throw { toString() { throw 1 } }")))

    @Test fun syntaxError() = assertTrue(failMsg(one("}")).startsWith("SyntaxError"))

    @Test fun timeoutThenRecovers() {
        val r = GraalScriptRunner(timeoutMs = 700)
        assertEquals(
            "Error: Script execution timed out after 700ms",
            failMsg(r.runOneShot("while(true){}", ins(), null)),
        )
        assertEquals(mapOf("a" to "1"), ok(r.runOneShot("output.a = 1", ins(), null)))
    }

    @Test fun defaultTimeoutText() {
        // default is 5000ms
        assertEquals(5000L, GraalScriptRunner().timeoutMs)
    }

    @Test fun sandboxGlobalsAbsent() {
        val names = listOf("require", "fetch", "setTimeout", "process", "Java", "Polyglot", "load", "print",
            "Graal", "setInterval", "queueMicrotask", "structuredClone", "TextEncoder", "URL", "atob", "Buffer",
            "loadWithNewGlobal", "readline", "quit", "performance")
        for (n in names) assertEquals(mapOf("t" to "undefined"), ok(one("output.t = typeof $n")), n)
    }

    @Test fun consoleIsInert() {
        assertEquals(mapOf("t" to "function"), ok(one("console.log('x'); console.error('y'); output.t = typeof console.log")))
    }

    @Test fun noRealmLeak() {
        ok(one("globalThis.leak = 1"))
        assertEquals(mapOf("t" to "undefined"), ok(one("output.t = typeof leak")))
    }

    @Test fun dataGlobalsOverwriteHarmless() {
        assertEquals(mapOf("n" to "1"), ok(one("__names = 'x'; __src = ''; __argv = 5; output.n = 1")))
    }

    @Test fun utcAndLocale() {
        assertEquals(mapOf("h" to "0", "s" to "1,234.5"),
            ok(one("output.h = new Date(0).getHours(); output.s = (1234.5).toLocaleString()")))
    }

    @Test fun es2024Syntax() {
        assertEquals(mapOf("v" to "3"), ok(one("const o = {a:{b:3}}; output.v = o?.a?.b ?? 0; class Z{}")))
    }

    @Test fun repeatingTrueIsDone() {
        val r = runner.runRepeating("return true", ins(), null, "")
        assertTrue((r as ScriptResult.Ok).value.done)
    }

    @Test fun repeatingOneIsNotDone() {
        val r = runner.runRepeating("return 1", ins(), null, "")
        assertEquals(false, (r as ScriptResult.Ok).value.done)
    }

    @Test fun repeatingStateRoundTrip() {
        val r = runner.runRepeating("state.n = (state.n||0)+1", ins(), null, "{}")
        assertEquals(RepeatingRun(false, "{\"n\":1}", emptyMap()), (r as ScriptResult.Ok).value)
        val r2 = runner.runRepeating("state.n = (state.n||0)+1; output.n = state.n", ins(), listOf("n"), "{\"n\":1}")
        assertEquals(RepeatingRun(false, "{\"n\":2}", mapOf("n" to "2")), (r2 as ScriptResult.Ok).value)
    }

    @Test fun repeatingStateReassignAndUndefined() {
        val r = runner.runRepeating("state = 5", ins(), null, "{}")
        assertEquals("5", (r as ScriptResult.Ok).value.stateJson)
        val u = runner.runRepeating("state = undefined", ins(), null, "{}")
        assertEquals(null, (u as ScriptResult.Ok).value.stateJson)
    }

    @Test fun repeatingStateNotJson() {
        assertEquals("Script state is not JSON", failMsg(runner.runRepeating("state.a = 1n", ins(), null, "{}")))
    }

    @Test fun repeatingStateTooBig() {
        assertEquals("Script state exceeds 64 KB",
            failMsg(runner.runRepeating("state.s = 'x'.repeat(70000)", ins(), null, "{}")))
    }

    @Test fun repeatingOutputsTooBig() {
        assertEquals("Script outputs exceed 64 KB",
            failMsg(runner.runRepeating("output.s = 'x'.repeat(70000)", ins(), null, "{}")))
    }

    @Test fun repeatingStateBytesAreUtf8() {
        // 30000 x 3-byte chars = 90000 bytes but only 30000 chars
        assertEquals("Script state exceeds 64 KB",
            failMsg(runner.runRepeating("state.s = '€'.repeat(30000)", ins(), null, "{}")))
    }

    @Test fun gate() {
        assertEquals(true, (runner.runGate("return 'false'", ins()) as ScriptResult.Ok).value)
        assertEquals(false, (runner.runGate("return 0", ins()) as ScriptResult.Ok).value)
        assertEquals(true, (runner.runGate("", ins()) as ScriptResult.Ok).value)
        assertEquals(false, (runner.runGate("return a === '1' && output === undefined", ins("a" to "2")) as ScriptResult.Ok).value)
        assertEquals(true, (runner.runGate("return output === 'zzz'", ins("output" to "zzz")) as ScriptResult.Ok).value)
        assertEquals("Error: g", failMsg(runner.runGate("throw new Error('g')", ins())))
    }
}
