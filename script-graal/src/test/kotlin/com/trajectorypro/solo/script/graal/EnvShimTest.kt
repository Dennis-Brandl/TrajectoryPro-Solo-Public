package com.trajectorypro.solo.script.graal

import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.testkit.EnvProbes
import com.trajectorypro.solo.engine.testkit.EnvProbes.BRIEF_PROBES
import com.trajectorypro.solo.engine.testkit.EnvProbes.EXTRA_PROBES
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * [com.trajectorypro.solo.engine.script.ScriptWrappers.ENV_SHIM] makes a host-zoned realm behave as the reference
 * engine, Node/V8 with TZ=UTC (D.3.1.6). Proven by forcing Graal to America/New_York / de-DE with the shim and
 * comparing every probe with Graal pinned to UTC / en-US by options, except where Graal-UTC itself differs from Node:
 * those probes assert the Node literal ([NODE_LITERALS], values from `TZ=UTC node` v24.21, ICU 78.3):
 *
 * | Probe kind                                   | Graal-UTC says                         | Node says                                       |
 * |----------------------------------------------|----------------------------------------|-------------------------------------------------|
 * | `toString` / `toTimeString` zone label        | `GMT+0000 (GMT)`                       | `GMT+0000 (Coordinated Universal Time)`         |
 * | default `resolvedOptions().timeZone`          | `GMT`                                  | `UTC`                                           |
 * | `timeZoneName: 'short'` (default zone)        | `GMT`                                  | `UTC`                                           |
 * | full `timeStyle` zone name (default zone)     | `Greenwich Mean Time`                  | `Coordinated Universal Time`                    |
 * | space before AM/PM in `format`/`toLocale*`    | U+202F                                 | U+0020 (`formatToParts`/`formatRange` keep U+202F in both) |
 *
 * Realm-shape probes (`Object.keys` / `getOwnPropertyNames` of `globalThis`, `Date`, `Date.prototype`, `Intl`) are
 * compared with the Graal-UTC realm: they check the shim adds or reorders nothing; a bare Node global differs by host
 * globals and property order, which is engine shape, not behaviour.
 */
class EnvShimTest {
    private val reference = GraalScriptRunner(timeZone = "UTC", locale = "en-US")
    private val shimmed = GraalScriptRunner(timeZone = "America/New_York", locale = "de-DE", applyEnvShim = true)
    private val unshimmed = GraalScriptRunner(timeZone = "America/New_York", locale = "de-DE")

    private fun probe(runner: GraalScriptRunner, p: String): String =
        when (val r = runner.runOneShot("output.r = String($p)", LinkedHashMap(), null)) {
            is ScriptResult.Ok -> "ok:" + r.value["r"]
            is ScriptResult.Failed -> "failed:" + r.message
        }

    private fun expected(p: String): String = NODE_LITERALS[p]?.let { "ok:$it" } ?: probe(reference, p)

    @TestFactory fun briefProbes() = BRIEF_PROBES.map { p ->
        DynamicTest.dynamicTest(p) { assertEquals(expected(p), probe(shimmed, p), p) }
    }

    @TestFactory fun extraProbes() = EXTRA_PROBES.map { p ->
        DynamicTest.dynamicTest(p) { assertEquals(expected(p), probe(shimmed, p), p) }
    }

    /** Keeps the Node table honest: each entry is a probe here and really differs in the Graal-UTC realm. */
    @Test fun nodeLiteralsAreNeededAndListed() {
        for ((p, node) in NODE_LITERALS) {
            assertTrue(p in BRIEF_PROBES || p in EXTRA_PROBES, p)
            assertNotEquals("ok:$node", probe(reference, p), p)
        }
    }

    /**
     * Keeps the shared full Node table ([EnvProbes.NODE_UTC], what the device runner is held to) consistent with this
     * test's expectations: Graal-UTC (or the Node literal above) agrees with it on every behaviour probe except the
     * one Graal cannot run (no `Intl.DurationFormat`).
     */
    @Test fun sharedNodeTableAgrees() {
        val graalLacks = setOf(EXTRA_PROBES.single { it.startsWith("typeof Intl.DurationFormat") })
        for (p in BRIEF_PROBES + EXTRA_PROBES) {
            if (p in EnvProbes.REALM_SHAPE) continue
            val node = EnvProbes.NODE_UTC[p]
            assertNotNull(node, p)
            if (p !in graalLacks) assertEquals("ok:$node", expected(p), p)
        }
    }

    /** Guards against a vacuous pass: the forced zone/locale really differs without the shim. */
    @Test fun forcedRealmDiffersWithoutShim() {
        for (p in listOf("new Date(0).getHours()", "(1234567.891).toLocaleString()", "new Date(0).toString()")) {
            assertNotEquals(probe(reference, p), probe(unshimmed, p), p)
        }
    }

    private companion object {
        /** Probe -> `String(probe)` in `TZ=UTC node` (v24.21), for probes where Graal-UTC differs from Node. */
        val NODE_LITERALS = mapOf(
            "new Date(0).toString()" to "Thu Jan 01 1970 00:00:00 GMT+0000 (Coordinated Universal Time)",
            "new Date(0).toLocaleString()" to "1/1/1970, 12:00:00 AM",
            "new Date(0).toLocaleTimeString()" to "12:00:00 AM",
            "JSON.stringify(Intl.DateTimeFormat().resolvedOptions().timeZone)" to "\"UTC\"",
            "new Date(Date.UTC(2026,6,1,1)).toString()" to "Wed Jul 01 2026 01:00:00 GMT+0000 (Coordinated Universal Time)",
            "new Date(Date.UTC(2026,6,1,1)).toTimeString()" to "01:00:00 GMT+0000 (Coordinated Universal Time)",
            "new Date(Date.UTC(2026,6,1,1)).toLocaleString()" to "7/1/2026, 1:00:00 AM",
            "new Date(Date.UTC(-50,6,1,1)).toString()" to "Sat Jul 01 -0050 01:00:00 GMT+0000 (Coordinated Universal Time)",
            "new Date(Date.UTC(2026,6,1)) + ''" to "Wed Jul 01 2026 00:00:00 GMT+0000 (Coordinated Universal Time)",
            "`\${new Date(0)}`" to "Thu Jan 01 1970 00:00:00 GMT+0000 (Coordinated Universal Time)",
            "new Date(0).toLocaleString('en-US', { timeZone: 'America/New_York' })" to "12/31/1969, 7:00:00 PM",
            "new Date(0).toLocaleString([])" to "1/1/1970, 12:00:00 AM",
            "new Intl.DateTimeFormat(undefined, { hour: 'numeric' }).format(0)" to "12 AM",
            "new Intl.DateTimeFormat(undefined, { timeZone: undefined }).resolvedOptions().timeZone" to "UTC",
            "new Intl.DateTimeFormat(undefined, { timeZoneName: 'short' }).format(0)" to "1/1/1970, UTC",
            "new Date(0).toLocaleString('en-US', { timeZoneName: 'short' })" to "1/1/1970, 12:00:00 AM UTC",
            "new Intl.DateTimeFormat(undefined, { dateStyle: 'full', timeStyle: 'full' }).format(0)" to
                "Thursday, January 1, 1970 at 12:00:00 AM Coordinated Universal Time",
            "[0, 3600000].map(new Intl.DateTimeFormat(undefined, { timeStyle: 'short' }).format).join(' / ')" to
                "12:00 AM / 1:00 AM",
            "[1234.5, new Date(0)].toLocaleString()" to "1,234.5,1/1/1970, 12:00:00 AM",
        )
    }
}

/** Every Graal runner case again, with the shim applied under the default UTC / en-US pin (must be a no-op). */
class GraalScriptRunnerWithShimTest : GraalScriptRunnerTest() {
    override val runner = GraalScriptRunner(applyEnvShim = true)
}
