package com.trajectorypro.solo.script.android

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.script.ScriptMessages
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.testkit.EnvProbes
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val TAG = "QuickJsScriptRunnerTest"

internal object QuickJsShared {
    val runner by lazy { QuickJsScriptRunner() }
    val unshimmed by lazy { QuickJsScriptRunner(applyEnvShim = false) }
}

/**
 * [ScriptContractCases] against [QuickJsScriptRunner]: every case except those asserting V8's own error text
 * ([ScriptCase.comparesV8ErrorText], spec D.3.2) or ECMA-402 locale output ([ScriptCase.requiresIntl]: the QuickJS
 * realm has no `Intl`).
 */
@RunWith(Parameterized::class)
class QuickJsScriptRunnerTest(private val case: ScriptCase) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<ScriptCase> =
            ScriptContractCases.cases { QuickJsShared.runner }.filter { !it.comparesV8ErrorText && !it.requiresIntl }
    }

    @Test fun contract() = case.run()
}

/**
 * The environment probes on QuickJS, on a device following America/New_York. Every `Date` probe gives the reference
 * (`TZ=UTC node`) result; probes that need `Intl` (absent in QuickJS) or ECMA-402 locale formatting are listed in
 * [NO_INTL] with the QuickJS value, so a change in either direction is seen.
 */
@RunWith(Parameterized::class)
class QuickJsEnvProbeTest(private val probe: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun probes(): List<String> =
            (EnvProbes.BRIEF_PROBES + EnvProbes.EXTRA_PROBES).filter { it !in EnvProbes.REALM_SHAPE }

        /**
         * Probe -> QuickJS result, for probes whose Node value depends on `Intl` / ECMA-402 locale data: `Intl` is
         * undefined (ReferenceError); `Number` / `BigInt` `toLocaleString` give `toString` text; `localeCompare` compares
         * code units; `Date` `toLocale*String` give the en-US default text from the UTC fields whatever the locale and
         * options (ENV_SHIM without `Intl`). Every other probe, `Date` ones included, matches Node exactly.
         */
        val NO_INTL: Map<String, String> = mapOf(
            "(1234567.891).toLocaleString()" to
                "ok:1234567.891",
            "new Intl.NumberFormat().format(1234.5)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "JSON.stringify(Intl.DateTimeFormat().resolvedOptions().timeZone)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "Intl.DateTimeFormat().resolvedOptions().locale" to
                "failed:ReferenceError: 'Intl' is not defined",
            "['b','a','B'].sort((x,y)=>x.localeCompare(y)).join()" to
                "ok:B,a,b",
            "Intl.NumberFormat.length + Intl.NumberFormat.name" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.DateTimeFormat() instanceof Intl.DateTimeFormat" to
                "failed:ReferenceError: 'Intl' is not defined",
            "Intl.DateTimeFormat.prototype.constructor === Intl.DateTimeFormat" to
                "failed:ReferenceError: 'Intl' is not defined",
            "Intl.DateTimeFormat() instanceof Intl.DateTimeFormat" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Date(0).toLocaleString(undefined, { month: 'long' })" to
                "ok:1/1/1970, 12:00:00 AM",
            "new Date(0).toLocaleString('en-US', { timeZone: 'America/New_York' })" to
                "ok:1/1/1970, 12:00:00 AM",
            "new Date(0).toLocaleDateString('en-GB')" to
                "ok:1/1/1970",
            "new Intl.DateTimeFormat().format(new Date(Date.UTC(2026,6,1,1)))" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.DateTimeFormat(undefined, { hour: 'numeric' }).format(0)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.DateTimeFormat(undefined, { timeZone: undefined }).resolvedOptions().timeZone" to
                "failed:ReferenceError: 'Intl' is not defined",
            "Intl.DateTimeFormat(undefined, { timeZone: 'Asia/Tokyo' }).resolvedOptions().timeZone" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.DateTimeFormat(undefined, { timeZoneName: 'short' }).format(0)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Date(0).toLocaleString('en-US', { timeZoneName: 'short' })" to
                "ok:1/1/1970, 12:00:00 AM",
            "new Intl.DateTimeFormat(undefined, { dateStyle: 'full', timeStyle: 'full' }).format(0)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.DateTimeFormat(undefined, { timeStyle: 'short' }).formatToParts(0).map(p => p.type + '=' + p.value).join('|')" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.DateTimeFormat(undefined, { timeStyle: 'short' }).formatRange(0, 3600000)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "[0, 3600000].map(new Intl.DateTimeFormat(undefined, { timeStyle: 'short' }).format).join(' / ')" to
                "failed:ReferenceError: 'Intl' is not defined",
            "(function(){ var f = new Intl.DateTimeFormat(); return (f.format === f.format) + ' ' + f.format.length + ' ' + JSON.stringify(f.format.name) + ' ' + typeof Object.getOwnPropertyDescriptor(Intl.DateTimeFormat.prototype, 'format').get; })()" to
                "failed:ReferenceError: 'Intl' is not defined",
            "(1234.5).toLocaleString('fr-FR')" to
                "ok:1234.5",
            "new Date(0).toLocaleTimeString('fr-FR')" to
                "ok:12:00:00 AM",
            "new Intl.NumberFormat().resolvedOptions().locale" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.NumberFormat(undefined, { style: 'currency', currency: 'EUR' }).format(1234.5)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.Collator().resolvedOptions().locale" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.Collator().compare('a', 'B')" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.PluralRules().resolvedOptions().locale" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.PluralRules([]).resolvedOptions().locale" to
                "failed:ReferenceError: 'Intl' is not defined",
            "Intl.PluralRules.prototype.resolvedOptions.name + Intl.PluralRules.prototype.resolvedOptions.length" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.PluralRules().select(1)" to
                "failed:ReferenceError: 'Intl' is not defined",
            "new Intl.RelativeTimeFormat().format(-1, 'day')" to
                "failed:ReferenceError: 'Intl' is not defined",
            "typeof Intl.ListFormat === 'function' ? new Intl.ListFormat().format(['a','b','c']) : 'n/a'" to
                "failed:ReferenceError: 'Intl' is not defined",
            "typeof Intl.DurationFormat === 'function' ? new Intl.DurationFormat().format({ hours: 1, minutes: 2 }) : 'n/a'" to
                "failed:ReferenceError: 'Intl' is not defined",
            "(12345.6789).toLocaleString(undefined, { maximumFractionDigits: 1 })" to
                "ok:12345.6789",
            "(12345n).toLocaleString()" to
                "ok:12345",
            "[1234.5, new Date(0)].toLocaleString()" to
                "ok:1234.5,1/1/1970, 12:00:00 AM",
            "'a'.localeCompare('B')" to
                "ok:31",
            "(function(){ try { Intl.PluralRules(); return 'no' } catch (e) { return e instanceof TypeError } })()" to
                "ok:false",
        )

        private val LOCALE_API = Regex("""Intl|toLocale|localeCompare""")
    }

    @Test fun matchesNodeExceptIntl() {
        val actual = Shared.probe(QuickJsShared.runner, probe)
        Log.i(TAG, "probe ${JSONObject.quote(probe)} => ${JSONObject.quote(actual)}")
        val expected = NO_INTL[probe]
        if (expected == null) {
            assertEquals(probe, "ok:" + EnvProbes.NODE_UTC.getValue(probe), actual)
        } else {
            assertTrue("allow-listed probe uses no locale API: $probe", LOCALE_API.containsMatchIn(probe))
            assertEquals(probe, expected, actual)
        }
    }
}

@RunWith(AndroidJUnit4::class)
class QuickJsScriptRunnerDeviceTest {
    private val runner get() = QuickJsShared.runner
    private fun one(r: QuickJsScriptRunner, src: String) = r.runOneShot(src, LinkedHashMap(), null)

    @Test fun deviceIsNotUtc() {
        assertNotEquals(0, TimeZone.getDefault().getOffset(0L))
    }

    /** Without the shim QuickJS follows the host zone (localtime): the Date probes are not vacuous. */
    @Test fun quickJsRealmDiffersWithoutShim() {
        for (p in listOf("new Date(0).getHours()", "new Date(0).toString()", "new Date(2026,0,1).toISOString()",
            "new Date(0).getTimezoneOffset()", "new Date(0).toLocaleString()")) {
            assertNotEquals(p, Shared.probe(runner, p), Shared.probe(QuickJsShared.unshimmed, p))
        }
    }

    /** After SANITIZE the QuickJS realm has only names a bare Node realm has, plus QuickJS's `InternalError`. */
    @Test fun sanitizedGlobalsAreStandard() {
        val r = Shared.probe(runner, "Object.getOwnPropertyNames(globalThis).filter(n => !n.startsWith('__')).sort().join()")
        Log.i(TAG, "globals $r")
        val names = r.removePrefix("ok:").split(',')
        val extra = names - Shared.NODE_GLOBALS.split(',').toSet() - "InternalError"
        assertEquals("non-Node globals: $extra", emptyList<String>(), extra)
    }

    @Test fun stackOverflowFailsAndRecovers() {
        val r = one(runner, "(function f(n) { return f(n + 1) })(0)")
        assertTrue("$r", r is ScriptResult.Failed && r.message.contains("stack overflow"))
        assertEquals(ScriptResult.Ok(mapOf("a" to "1")), one(runner, "output.a = 1"))
    }

    @Test fun mainThreadThrows() {
        var thrown: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try { one(runner, "output.a = 1") } catch (t: Throwable) { thrown = t }
        }
        assertTrue("expected IllegalStateException but was $thrown", thrown is IllegalStateException)
    }

    @Test fun closedRunnerReportsShutdown() {
        val r = QuickJsScriptRunner()
        assertEquals(ScriptResult.Ok(mapOf("a" to "1")), one(r, "output.a = 1"))
        r.close()
        assertEquals(ScriptResult.Failed(ScriptMessages.SHUTDOWN), one(r, "output.a = 1"))
        r.close() // idempotent
    }

    /** Closing the runner stops an evaluation in flight on another thread. */
    @Test fun closeStopsRunningScript() {
        val r = QuickJsScriptRunner(timeoutMs = 60_000)
        val started = CountDownLatch(1)
        var result: ScriptResult<*>? = null
        val t = thread {
            started.countDown()
            result = one(r, "while(true){}")
        }
        started.await()
        Thread.sleep(300)
        val t0 = System.nanoTime()
        r.close()
        t.join(5000)
        assertTrue("evaluation still running ${(System.nanoTime() - t0) / 1_000_000}ms after close", !t.isAlive)
        assertEquals(ScriptResult.Failed(ScriptMessages.SHUTDOWN), result)
    }

    @Test fun customTimeoutText() {
        val r = QuickJsScriptRunner(timeoutMs = 700)
        try {
            assertEquals(ScriptResult.Failed("Error: Script execution timed out after 700ms"), one(r, "while(true){}"))
            assertEquals(ScriptResult.Ok(mapOf("a" to "1")), one(r, "output.a = 1"))
        } finally {
            r.close()
        }
    }

    /** A script cannot catch the timeout (the interrupt is uncatchable in QuickJS). */
    @Test fun timeoutIsUncatchable() {
        val r = QuickJsScriptRunner(timeoutMs = 500)
        try {
            assertEquals(ScriptResult.Failed("Error: Script execution timed out after 500ms"),
                one(r, "for (;;) { try { while(true){} } catch (e) { output.caught = String(e) } }"))
        } finally {
            r.close()
        }
    }

    /** A smaller heap cap is honoured. */
    @Test fun customHeapCap() {
        val r = QuickJsScriptRunner(maxHeapBytes = 8L * 1024 * 1024)
        try {
            assertEquals(ScriptResult.Failed(ScriptMessages.OOM), one(r, "output.s = 'x'.repeat(16 * 1024 * 1024)"))
            assertEquals(ScriptResult.Ok(mapOf("n" to "4194304")), one(r, "output.n = 'x'.repeat(4 * 1024 * 1024).length"))
        } finally {
            r.close()
        }
    }

    /** Each evaluation owns its context on the calling thread: concurrent callers do not interfere. */
    @Test fun concurrentCallers() {
        val results = arrayOfNulls<ScriptResult<*>>(4)
        val go = CountDownLatch(1)
        val threads = (0 until 4).map { i ->
            thread {
                go.await(5, TimeUnit.SECONDS)
                results[i] = runner.runOneShot(
                    "let s = 0; for (let k = 0; k < 200000; k++) s += k % 7; output.r = Number(i) + s",
                    linkedMapOf("i" to "$i"), null,
                )
            }
        }
        go.countDown()
        threads.forEach { it.join(20_000) }
        for (i in 0 until 4) assertEquals(ScriptResult.Ok(mapOf("r" to "${i + 599994}")), results[i])
    }

    /**
     * A missing or broken native library (the binding loads it in a static initialiser) fails each script with
     * [ScriptMessages.STOPPED] instead of throwing an [Error] through the engine's unit of work.
     */
    @Test fun nativeLibraryFailureIsAFailedScript() {
        for (err in listOf<() -> Throwable>(
            { UnsatisfiedLinkError("dlopen failed: libquickjs.so") },
            { ExceptionInInitializerError(RuntimeException("load")) },
            { NoClassDefFoundError("Could not initialize class com.dokar.quickjs.QuickJs") },
        )) {
            val r = QuickJsScriptRunner(newEngine = { throw err() })
            val failed = ScriptResult.Failed(ScriptMessages.STOPPED)
            assertEquals(failed, one(r, "output.a = 1"))
            assertEquals(failed, r.runGate("return true", LinkedHashMap()))
            assertEquals(failed, r.runRepeating("return true", LinkedHashMap(), null, ""))
            r.close()
        }
    }

    /** [ScriptRunners] probes the library when it picks QuickJS, so a broken one shows at creation. */
    @Test fun factoryReportsBrokenNativeLibrary() {
        val thrown = try {
            ScriptRunners.createQuickJs { throw UnsatisfiedLinkError("dlopen failed: libquickjs.so") }
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertTrue("expected IllegalStateException", thrown != null)
        assertTrue("${thrown!!.cause}", thrown.cause is UnsatisfiedLinkError)
        ScriptRunners.createQuickJs { QuickJsScriptRunner.engineVersion() }.close() // the real library loads
    }

    @Test fun factoryForcesQuickJs() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val r = ScriptRunners.create(ctx, forceQuickJs = true)
        try {
            assertTrue("$r", r is QuickJsScriptRunner)
            assertEquals(ScriptResult.Ok(mapOf("a" to "1")), r.runOneShot("output.a = 1", LinkedHashMap(), null))
        } finally {
            (r as AutoCloseable).close()
        }
        val d = ScriptRunners.describe(ctx, forceQuickJs = true)
        Log.i(TAG, "describe: $d")
        assertTrue(d, d.startsWith("QuickJS"))
        assertTrue(d, QuickJsScriptRunner.engineVersion() in d)
    }

    /** Median wall time of 20 one-shot runs (recorded in the task report). */
    @Test fun latency() {
        runner.runOneShot("output.a = 1", LinkedHashMap(), null)
        val times = (1..20).map {
            val t0 = System.nanoTime()
            val r = runner.runOneShot("output.s = Number(a) + 1", linkedMapOf("a" to "1"), null)
            val ms = (System.nanoTime() - t0) / 1e6
            assertEquals(ScriptResult.Ok(mapOf("s" to "2")), r)
            ms
        }.sorted()
        Log.i(TAG, "latency ms sorted=${times.map { "%.1f".format(it) }} median=${"%.1f".format((times[9] + times[10]) / 2)}")
    }
}
