package com.trajectorypro.solo.script.android

import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptMessages
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.WrappedScriptRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * One contract case. [comparesV8ErrorText] marks cases that assert V8's own error message text, which a non-V8
 * runner (QuickJS) skips. [requiresIntl] marks cases that assert ECMA-402 (`Intl`) locale formatting, which a realm
 * without `Intl` (QuickJS) cannot give; the zone half of such a case is repeated in a case without the flag.
 */
data class ScriptCase(
    val name: String,
    val comparesV8ErrorText: Boolean,
    val run: () -> Unit,
    val requiresIntl: Boolean = false,
) {
    override fun toString() = name
}

/**
 * The device script-runner contract (spec D.3), shared by every on-device [WrappedScriptRunner]. [runner] must return
 * a runner with the default 5000 ms timeout; it may return the same instance on every call.
 */
object ScriptContractCases {
    private const val TIMEOUT = "Error: Script execution timed out after 5000ms"

    fun cases(runner: () -> WrappedScriptRunner): List<ScriptCase> {
        fun ins(vararg p: Pair<String, String>) = LinkedHashMap(mapOf(*p))
        fun one(src: String, inputs: LinkedHashMap<String, String> = ins(), specs: List<String>? = null) =
            runner().runOneShot(src, inputs, specs)
        fun <T> ok(r: ScriptResult<T>): T {
            assertTrue("expected Ok but was $r", r is ScriptResult.Ok)
            return (r as ScriptResult.Ok).value
        }
        fun failMsg(r: ScriptResult<*>): String {
            assertTrue("expected Failed but was $r", r is ScriptResult.Failed)
            return (r as ScriptResult.Failed).message
        }
        fun rep(src: String, state: String, specs: List<String>? = null) =
            runner().runRepeating(src, ins(), specs, state)
        fun gate(src: String, inputs: LinkedHashMap<String, String> = ins()) = runner().runGate(src, inputs)
        fun case(name: String, run: () -> Unit) = ScriptCase(name, false, run)
        fun v8Case(name: String, run: () -> Unit) = ScriptCase(name, true, run)
        fun intlCase(name: String, run: () -> Unit) = ScriptCase(name, false, run, requiresIntl = true)

        return listOf(
            // ---- one-shot outputs (D.3.3) ----
            case("sum") {
                assertEquals(mapOf("sum" to "5"), ok(one("output.sum = Number(a) + Number(b)", ins("a" to "2", "b" to "3"))))
            },
            case("inputsAreStrings") {
                assertEquals(mapOf("t" to "string|2"), ok(one("output.t = typeof a + '|' + a", ins("a" to "2"))))
            },
            case("arrayToString") { assertEquals(mapOf("x" to "1,2,3"), ok(one("output.x = [1,[2,3]]"))) },
            case("stringConversions") {
                val src = listOf(
                    "output.n = null", "output.t = true", "output.o = {a: 1}", "output.big = 1e21", "output.nz = -0",
                    "output.nan = NaN", "output.bi = 10n", "output.sym = Symbol('s')", "output.f = 0.1 + 0.2",
                    "output.d = new Date(0)", "output.c = { toString() { return 'custom' } }", "output.e = ''",
                ).joinToString("; ")
                assertEquals(
                    linkedMapOf(
                        "n" to "null", "t" to "true", "o" to "[object Object]", "big" to "1e+21", "nz" to "0",
                        "nan" to "NaN", "bi" to "10", "sym" to "Symbol(s)", "f" to "0.30000000000000004",
                        "d" to "Thu Jan 01 1970 00:00:00 GMT+0000 (Coordinated Universal Time)", "c" to "custom",
                        "e" to "",
                    ),
                    ok(one(src)),
                )
            },
            case("undefinedWithSpec") { assertEquals(mapOf("u" to null), ok(one("output.u = undefined", specs = listOf("u")))) },
            case("undefinedWithoutSpec") { assertEquals(mapOf("u" to null), ok(one("output.u = undefined"))) },
            case("unsetKeyAbsent") { assertEquals(emptyMap<String, String?>(), ok(one("output.q = 1", specs = listOf("u")))) },
            case("specSelectsKeys") {
                assertEquals(mapOf("b" to "2"), ok(one("output.a = 1; output.b = 2", specs = listOf("b"))))
            },
            case("inheritedKeyIgnored") {
                assertEquals(emptyMap<String, String?>(), ok(one("Object.prototype.inh = 1", specs = listOf("inh"))))
            },
            case("noSpecKeyOrder") {
                val r = ok(one("output.b = 1; output.a = 2; output[5] = 3; output[1] = 4"))
                assertEquals(listOf("1", "5", "b", "a"), r.keys.toList())
            },
            case("inputNamedOutputShadowed") { assertEquals(mapOf("k" to "1"), ok(one("output.k = 1", ins("output" to "zzz")))) },
            case("emptySourceShortCircuits") {
                assertEquals(emptyMap<String, String?>(), ok(one("")))
                assertEquals(RepeatingRun(true, "{}", emptyMap()), ok(rep("", "")))
                assertEquals(true, ok(gate("")))
            },
            case("unicodeRoundTrip") {
                val s = "€   \"q\" \\ \n 😀"
                assertEquals(mapOf("s" to s), ok(one("output.s = a", ins("a" to s))))
            },
            // ---- errors (D.3.2.5) ----
            case("throwsError") { assertEquals("Error: boom", failMsg(one("throw new Error('boom')"))) },
            case("throwsNumber") { assertEquals("42", failMsg(one("throw 42"))) },
            case("throwsUnreadable") {
                assertEquals(ScriptMessages.UNREADABLE_ERROR, failMsg(one("throw { toString() { throw 1 } }")))
            },
            case("syntaxError") { assertTrue(failMsg(one("}")).startsWith("SyntaxError")) },
            v8Case("referenceErrorText") { assertEquals("ReferenceError: nope is not defined", failMsg(one("nope()"))) },
            v8Case("typeErrorText") {
                assertEquals(
                    "TypeError: Cannot read properties of undefined (reading 'x')",
                    failMsg(one("let u; output.v = u.x")),
                )
            },
            // ---- limits (D.3.2) ----
            case("timeoutThenRecovers") {
                assertEquals(TIMEOUT, failMsg(one("while(true){}")))
                val t0 = System.nanoTime()
                assertEquals(mapOf("a" to "1"), ok(one("output.a = 1")))
                val ms = (System.nanoTime() - t0) / 1_000_000
                assertTrue("recovery took ${ms}ms", ms < 2000)
            },
            case("outOfMemoryThenRecovers") {
                assertEquals(ScriptMessages.OOM, failMsg(one("const a=[]; while(true) a.push(new Array(1e6).fill(1))")))
                assertEquals(mapOf("a" to "1"), ok(one("output.a = 1")))
            },
            // ---- realm (D.3.1) ----
            case("freshRealm") {
                ok(one("globalThis.leak = 1; Array.prototype.polluted = 2"))
                assertEquals(mapOf("t" to "undefined|undefined"), ok(one("output.t = typeof leak + '|' + typeof [].polluted")))
            },
            case("sandboxGlobalsAbsent") {
                val names = listOf(
                    "require", "fetch", "setTimeout", "android", "process", "setInterval", "queueMicrotask",
                    "structuredClone", "TextEncoder", "URL", "atob", "Buffer", "performance", "XMLHttpRequest",
                    "importScripts", "postMessage", "navigator", "location", "WebSocket", "Temporal",
                )
                for (n in names) assertEquals(n, mapOf("t" to "undefined"), ok(one("output.t = typeof $n")))
            },
            case("noTemporalViaDate") {
                assertEquals(mapOf("t" to "undefined"), ok(one("output.t = typeof Date.prototype.toTemporalInstant")))
            },
            case("consoleIsInert") {
                assertEquals(
                    mapOf("t" to "function"),
                    ok(one("console.log('x'); console.error('y'); output.t = typeof console.log")),
                )
            },
            case("dataGlobalsOverwriteHarmless") {
                assertEquals(mapOf("n" to "1"), ok(one("__names = 'x'; __src = ''; __argv = 5; output.n = 1")))
            },
            case("utcDateFields") {
                assertEquals(
                    mapOf("h" to "0", "o" to "0", "y" to "2026-01-01T00:00:00.000Z", "s" to "1/1/1970, 12:00:00 AM"),
                    ok(one("output.h = new Date(0).getHours(); output.o = new Date(0).getTimezoneOffset(); " +
                        "output.y = new Date(2026,0,1).toISOString(); output.s = new Date(0).toLocaleString()")),
                )
            },
            intlCase("utcAndLocale") {
                assertEquals(
                    mapOf("h" to "0", "s" to "1,234.5"),
                    ok(one("output.h = new Date(0).getHours(); output.s = (1234.5).toLocaleString()")),
                )
            },
            case("es2024Syntax") {
                assertEquals(
                    mapOf("v" to "3"),
                    ok(one("const o = {a:{b:3}}; output.v = o?.a?.b ?? 0; class Z { #p = 1 }; [1].at(-1); Object.groupBy([], x => x)")),
                )
            },
            // ---- repeating (D.3.4) ----
            case("repeatingTrueIsDone") { assertTrue(ok(rep("return true", "")).done) },
            case("repeatingOneIsNotDone") { assertEquals(false, ok(rep("return 1", "")).done) },
            case("repeatingStateRoundTrip") {
                assertEquals(RepeatingRun(false, "{\"n\":1}", emptyMap()), ok(rep("state.n = (state.n||0)+1", "{}")))
                assertEquals(
                    RepeatingRun(false, "{\"n\":2}", mapOf("n" to "2")),
                    ok(rep("state.n = (state.n||0)+1; output.n = state.n", "{\"n\":1}", listOf("n"))),
                )
                assertEquals(RepeatingRun(true, "{\"n\":1}", emptyMap()), ok(rep("state.n = 1; return true", "")))
            },
            case("repeatingStateReassignAndUndefined") {
                assertEquals("5", ok(rep("state = 5", "{}")).stateJson)
                assertEquals(null, ok(rep("state = undefined", "{}")).stateJson)
            },
            case("repeatingStateNotJson") {
                assertEquals(ScriptMessages.STATE_NOT_JSON, failMsg(rep("state.a = 1n", "{}")))
            },
            case("repeatingThrows") { assertEquals("Error: r", failMsg(rep("throw new Error('r')", "{}"))) },
            case("repeatingStateTooBig") {
                assertEquals(ScriptMessages.STATE_TOO_BIG, failMsg(rep("state.s = 'x'.repeat(70000)", "{}")))
            },
            case("repeatingOutputsTooBig") {
                assertEquals(ScriptMessages.OUTPUT_TOO_BIG, failMsg(rep("output.s = 'x'.repeat(70000)", "{}")))
            },
            case("repeatingStateBytesAreUtf8") {
                assertEquals(ScriptMessages.STATE_TOO_BIG, failMsg(rep("state.s = '€'.repeat(30000)", "{}")))
            },
            case("repeatingJustUnderCap") {
                // {"s":"..."} = 8 bytes of framing
                assertTrue(ok(rep("state.s = 'x'.repeat(65536 - 8)", "{}")).stateJson!!.length == 65536)
            },
            // ---- gate (D.3.5) ----
            case("gate") {
                assertEquals(true, ok(gate("return 'false'")))
                assertEquals(false, ok(gate("return 0")))
                assertEquals(false, ok(gate("return a === '1' && output === undefined", ins("a" to "2"))))
                assertEquals(true, ok(gate("return output === 'zzz'", ins("output" to "zzz"))))
                assertEquals("Error: g", failMsg(gate("throw new Error('g')")))
            },
        )
    }
}
