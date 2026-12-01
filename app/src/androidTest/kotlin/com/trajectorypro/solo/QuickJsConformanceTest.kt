package com.trajectorypro.solo

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.RoomEngineStore
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.data.open
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.testkit.EngineFactory
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.script.android.QuickJsScriptRunner
import java.time.ZoneOffset
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The reference execution fixtures on the device with the script fallback: the real Room store (a fresh in-memory
 * [SoloDatabase] per fixture) and one shared [QuickJsScriptRunner].
 */
@RunWith(Parameterized::class)
class QuickJsConformanceTest(private val id: String) {
    @Test
    fun exec() {
        val f = ExecutionHarness.candidates().single { it.testId == id }
        val r = harness.run(f)
        assertTrue("${f.testId}: ${r.detail}", r.pass)
    }

    @Test
    fun suiteSizeIsThatOfTheReferenceSuite() {
        if (id != ExecutionHarness.candidates().first().testId) return
        assertEquals(51, ExecutionHarness.candidates().size)
    }

    companion object {
        private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
        private val opened = java.util.Collections.synchronizedList(mutableListOf<SoloDatabase>())
        private val runner by lazy { QuickJsScriptRunner() }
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
        fun ids(): List<String> = ExecutionHarness.candidates().map { it.testId }
    }
}
