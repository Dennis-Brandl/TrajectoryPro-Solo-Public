package com.trajectorypro.solo

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.RoomEngineStore
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.data.open
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.testkit.ReloadScenarios
import com.trajectorypro.solo.engine.testkit.ReloadWorld
import com.trajectorypro.solo.script.android.SandboxScriptRunner
import java.time.ZoneOffset
import java.util.UUID
import org.junit.After
import org.junit.AfterClass
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Reload safety on a FILE database: [ReloadWorld.reload] closes the [SoloDatabase], reopens the same
 * file and builds a new store and engine on the same clock (an app process restart).
 */
@RunWith(Parameterized::class)
class DeviceReloadTest(private val name: String) {
    private val names = mutableListOf<String>()
    private val dbs = mutableListOf<SoloDatabase>()

    private inner class DeviceWorld : ReloadWorld {
        val dbName = "reload-${UUID.randomUUID()}.db".also { names += it }
        private var db = open()
        override var store: EngineStore = RoomEngineStore(db)
        override val clock = FakeClock(ExecutionHarness.START_MS)
        override var engine = newEngine()
        private fun open() = SoloDatabase.open(ctx, dbName).also { dbs += it }
        private fun newEngine() = MissionEngine(store, clock, runner, zone = ZoneOffset.UTC)
        override fun reload() {
            db.close()
            db = open()
            store = RoomEngineStore(db)
            engine = newEngine()
        }
    }

    @After
    fun cleanup() {
        dbs.forEach { runCatching { it.close() } }
        names.forEach { ctx.deleteDatabase(it) }
    }

    @Test
    fun scenario() {
        ReloadScenarios { DeviceWorld() }.scenarios().single { it.first == name }.second()
    }

    companion object {
        private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
        private val runner by lazy { SandboxScriptRunner(ctx) }

        @JvmStatic
        @AfterClass
        fun tearDown() {
            runCatching { runner.close() }
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun names(): List<String> = ReloadScenarios { error("names only") }.scenarios().map { it.first }
    }
}
