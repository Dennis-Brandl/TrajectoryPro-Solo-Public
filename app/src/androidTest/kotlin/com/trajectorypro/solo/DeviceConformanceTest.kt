package com.trajectorypro.solo

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.RoomEngineStore
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.data.open
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.testkit.ConformanceSuite
import com.trajectorypro.solo.engine.testkit.EngineFactory
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.testkit.SampleWorkflows
import com.trajectorypro.solo.engine.testkit.ValidationHarness
import com.trajectorypro.solo.script.android.SandboxScriptRunner
import java.time.ZoneOffset
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The reference conformance suite on the device: the real Room store (a fresh in-memory [SoloDatabase]
 * per fixture) and one shared [SandboxScriptRunner]. Groups: "exec:<id>", "val:<id>", "sample:<file>".
 */
@RunWith(Parameterized::class)
class DeviceConformanceTest(private val key: String) {
    @Test
    fun case() {
        val kind = key.substringBefore(':')
        val id = key.substringAfter(':')
        when (kind) {
            "exec" -> {
                val f = ExecutionHarness.candidates().single { it.testId == id }
                val r = harness.run(f)
                assertTrue("${f.testId}: ${r.detail}", r.pass)
            }
            "val" -> {
                val f = ConformanceSuite.load("validation").single { it.testId == id }
                val r = ValidationHarness.run(f)
                assertTrue("${f.testId}: ${r.detail}", r.pass)
            }
            "sample" -> {
                val c = SampleWorkflows.all().single { it.file == id }
                SampleWorkflows.checkValidation(c)
                SampleWorkflows.checkCapability(c)
            }
            else -> error(key)
        }
    }

    @Test
    fun suiteSizesAreThoseOfTheReferenceSuite() {
        if (key != "exec:" + ExecutionHarness.candidates().first().testId) return
        assertEquals(51, ExecutionHarness.candidates().size)
        assertEquals(39, ConformanceSuite.load("validation").size)
        assertEquals(12, SampleWorkflows.all().size)
    }

    companion object {
        private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
        private val opened = java.util.Collections.synchronizedList(mutableListOf<SoloDatabase>())
        private val runner by lazy { SandboxScriptRunner(ctx) }
        private val harness by lazy {
            ExecutionHarness(
                newStore = { SoloDatabase.open(ctx, null).also { opened += it }.let { RoomEngineStore(it) } },
                engines = EngineFactory { store, clock -> MissionEngine(store, clock, runner, zone = ZoneOffset.UTC) },
            )
        }

        @JvmStatic
        @AfterClass
        fun tearDown() {
            opened.forEach { runCatching { it.close() } }
            runCatching { runner.close() }
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun keys(): List<String> =
            ExecutionHarness.candidates().map { "exec:${it.testId}" } +
                ConformanceSuite.load("validation").map { "val:${it.testId}" } +
                SampleWorkflows.all().map { "sample:${it.file}" }
    }
}
