package com.trajectorypro.solo.script.android

import android.util.Log
import androidx.javascriptengine.JavaScriptSandbox
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.script.ScriptMessages
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.WrappedScriptRunner
import com.trajectorypro.solo.engine.testkit.EnvProbes
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val TAG = "SandboxScriptRunnerTest"

/** One runner per test process: the sandbox connection is shared, every evaluation gets a fresh isolate. */
internal object Shared {
    val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    val runner by lazy { SandboxScriptRunner(context) }
    val unshimmed by lazy { SandboxScriptRunner(context, applyEnvShim = false) }

    /** Global names of a bare Node 24 V8 realm (`vm.runInNewContext`, `TZ=UTC node` v24.21), sorted. */
    const val NODE_GLOBALS =
        "AggregateError,Array,ArrayBuffer,AsyncDisposableStack,Atomics,BigInt,BigInt64Array,BigUint64Array," +
            "Boolean,DataView,Date,DisposableStack,Error,EvalError,FinalizationRegistry,Float16Array,Float32Array," +
            "Float64Array,Function,Infinity,Int16Array,Int32Array,Int8Array,Intl,Iterator,JSON,Map,Math,NaN,Number," +
            "Object,Promise,Proxy,RangeError,ReferenceError,Reflect,RegExp,Set,SharedArrayBuffer,String," +
            "SuppressedError,Symbol,SyntaxError,TypeError,URIError,Uint16Array,Uint32Array,Uint8Array," +
            "Uint8ClampedArray,WeakMap,WeakRef,WeakSet,WebAssembly,console,decodeURI,decodeURIComponent,encodeURI," +
            "encodeURIComponent,escape,eval,globalThis,isFinite,isNaN,parseFloat,parseInt,undefined,unescape"

    fun probe(r: WrappedScriptRunner, p: String): String =
        when (val res = r.runOneShot("output.r = String($p)", LinkedHashMap(), null)) {
            is ScriptResult.Ok -> "ok:" + res.value["r"]
            is ScriptResult.Failed -> "failed:" + res.message
        }
}

/** [ScriptContractCases] against [SandboxScriptRunner] on the device's JavaScriptSandbox (V8). */
@RunWith(Parameterized::class)
class SandboxScriptRunnerTest(private val case: ScriptCase) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<ScriptCase> = ScriptContractCases.cases { Shared.runner }
    }

    @Test fun contract() = case.run()
}

/**
 * The environment probes give the reference (`TZ=UTC node`) results although this device follows its own zone
 * (America/New_York on the test emulator) and locale (D.3.1.6, ruling R5).
 */
@RunWith(Parameterized::class)
class SandboxEnvProbeTest(private val probe: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun probes(): List<String> =
            (EnvProbes.BRIEF_PROBES + EnvProbes.EXTRA_PROBES).filter { it !in EnvProbes.REALM_SHAPE }

        /**
         * Probes where this WebView's V8/ICU date patterns differ from Node 24's in whitespace only, with the device
         * value. Node keeps U+202F before AM/PM and U+2009 around the range dash in `formatToParts` / `formatRange`
         * (only `format` / `toLocale*String` get U+0020, which ENV_SHIM reproduces); the WebView's patterns use plain
         * spaces in every API. Not zone / locale: an unshimmed realm with explicit `en-US` / `UTC` gives the same text. Ruling R6: accepted as device text, not normalised.
         */
        val DEVICE_ICU_WHITESPACE = mapOf(
            "new Intl.DateTimeFormat(undefined, { timeStyle: 'short' }).formatToParts(0).map(p => p.type + '=' + p.value).join('|')" to
                "hour=12|literal=:|minute=00|literal= |dayPeriod=AM",
            "new Intl.DateTimeFormat(undefined, { timeStyle: 'short' }).formatRange(0, 3600000)" to
                "12:00 – 1:00 AM",
        )
    }

    @Test fun matchesNode() {
        val device = DEVICE_ICU_WHITESPACE[probe]
        if (device == null) {
            assertEquals(probe, "ok:" + EnvProbes.NODE_UTC.getValue(probe), Shared.probe(Shared.runner, probe))
        } else {
            assertNotEquals(probe, EnvProbes.NODE_UTC.getValue(probe), device)
            assertEquals(probe, "ok:$device", Shared.probe(Shared.runner, probe))
            // Same text with zone and locale explicit in a realm without the shim: the patterns, not the shim.
            val explicit = probe.replace("(undefined, {", "('en-US', { timeZone: 'UTC',")
            assertEquals(explicit, "ok:$device", Shared.probe(Shared.unshimmed, explicit))
        }
    }
}

@RunWith(AndroidJUnit4::class)
class SandboxScriptRunnerDeviceTest {
    private val runner get() = Shared.runner

    @Test fun deviceIsNotUtc() {
        // Guards against a vacuous probe pass: the emulator really follows a non-UTC zone.
        assertNotEquals(0, TimeZone.getDefault().getOffset(0L))
    }

    /** The shim adds, removes or reorders nothing in the realm's shape (compared with an unshimmed device realm). */
    @Test fun realmShapeUnchangedByShim() {
        for (p in EnvProbes.REALM_SHAPE) {
            val shimmed = Shared.probe(runner, p)
            Log.i(TAG, "shape $p = $shimmed")
            assertEquals(p, Shared.probe(Shared.unshimmed, p), shimmed)
        }
    }

    /**
     * After SANITIZE the device realm has exactly the global names of a bare Node 24 V8 realm (`vm.runInNewContext`,
     * `TZ=UTC node` v24.21), plus the wrapper's data globals: no device-only global (`android`, `Temporal`) is left.
     */
    @Test fun sanitizedGlobalsMatchNodeRealm() {
        val node = Shared.NODE_GLOBALS
        val nodeIntl = "Collator,DateTimeFormat,DisplayNames,DurationFormat,ListFormat,Locale,NumberFormat,PluralRules," +
            "RelativeTimeFormat,Segmenter,getCanonicalLocales,supportedValuesOf"
        val p = "Object.getOwnPropertyNames(globalThis).filter(n => !n.startsWith('__')).sort().join() + ' | ' + " +
            "Object.getOwnPropertyNames(Intl).sort().join()"
        assertEquals("ok:$node | $nodeIntl", Shared.probe(runner, p))
    }

    /** Without the shim the device realm follows the host zone: the probes are not vacuous. */
    @Test fun deviceRealmDiffersWithoutShim() {
        for (p in listOf("new Date(0).getHours()", "new Date(0).toString()",
            "JSON.stringify(Intl.DateTimeFormat().resolvedOptions().timeZone)")) {
            assertNotEquals(p, Shared.probe(runner, p), Shared.probe(Shared.unshimmed, p))
        }
    }

    @Test fun mainThreadThrows() {
        var thrown: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try { runner.runOneShot("output.a = 1", LinkedHashMap(), null) } catch (t: Throwable) { thrown = t }
        }
        assertTrue("expected IllegalStateException but was $thrown", thrown is IllegalStateException)
    }

    @Test fun closedRunnerReportsShutdown() {
        val r = SandboxScriptRunner(Shared.context)
        assertEquals(ScriptResult.Ok(mapOf("a" to "1")), r.runOneShot("output.a = 1", LinkedHashMap(), null))
        r.close()
        assertEquals(ScriptResult.Failed(ScriptMessages.SHUTDOWN), r.runOneShot("output.a = 1", LinkedHashMap(), null))
        r.close() // idempotent
    }

    @Test fun customTimeoutText() {
        val r = SandboxScriptRunner(Shared.context, timeoutMs = 700)
        try {
            assertEquals(ScriptResult.Failed("Error: Script execution timed out after 700ms"),
                r.runOneShot("while(true){}", LinkedHashMap(), null))
            assertEquals(ScriptResult.Ok(mapOf("a" to "1")), r.runOneShot("output.a = 1", LinkedHashMap(), null))
        } finally {
            r.close()
        }
    }

    @Test fun factoryPicksSandbox() {
        assumeTrue(JavaScriptSandbox.isSupported())
        val r = ScriptRunners.create(Shared.context)
        try {
            assertTrue(r is SandboxScriptRunner)
            assertEquals(ScriptResult.Ok(mapOf("a" to "1")), r.runOneShot("output.a = 1", LinkedHashMap(), null))
        } finally {
            (r as AutoCloseable).close()
        }
        val d = ScriptRunners.describe(Shared.context)
        Log.i(TAG, "describe: $d")
        assertTrue(d, d.startsWith("JavaScriptSandbox"))
    }

    /** Median wall time of 20 one-shot runs on a warm connection (recorded in the task report). */
    @Test fun latency() {
        runner.runOneShot("output.a = 1", LinkedHashMap(), null) // warm the connection
        val times = (1..20).map {
            val t0 = System.nanoTime()
            val r = runner.runOneShot("output.s = Number(a) + 1", linkedMapOf("a" to "1"), null)
            val ms = (System.nanoTime() - t0) / 1e6
            assertEquals(ScriptResult.Ok(mapOf("s" to "2")), r)
            ms
        }.sorted()
        Log.i(TAG, "latency ms sorted=${times.map { "%.1f".format(it) }} median=${"%.1f".format((times[9] + times[10]) / 2)}")
    }

    /** Diagnostic: the raw sandbox global names (before SANITIZE), for the device-vs-Graal diff in the report. */
    @Test fun dumpRawGlobals() {
        val names = Shared.runner.evaluateRaw(
            "Object.getOwnPropertyNames(globalThis).sort().join(',') + ' || date.proto=' + " +
                "Object.getOwnPropertyNames(Date.prototype).sort().join(',') + ' || intl=' + " +
                "Object.getOwnPropertyNames(Intl).sort().join(',') + ' || android=' + " +
                "(typeof android === 'object' ? Object.getOwnPropertyNames(android).join(',') + ' ' + " +
                "JSON.stringify(Object.getOwnPropertyDescriptor(globalThis, 'android')) : typeof android)",
        )
        Log.i(TAG, "rawGlobals $names")
    }
}
