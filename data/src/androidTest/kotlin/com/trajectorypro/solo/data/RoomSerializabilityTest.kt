package com.trajectorypro.solo.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.testkit.EngineFactory
import com.trajectorypro.solo.engine.testkit.EnvRegistrySerializabilityContract
import java.time.ZoneOffset
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [EnvRegistrySerializabilityContract] against a file-backed (WAL) Room store. The contract's
 * workflows contain no SCRIPT or GATE script, so the engine gets a runner that refuses every call
 * (GraalJS does not exist on Android).
 */
@RunWith(AndroidJUnit4::class)
class RoomSerializabilityTest {
    private object NoScripts : ScriptRunner {
        private fun refuse(): Nothing = throw AssertionError("the serializability contract runs no scripts")
        override fun runOneShot(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?): ScriptResult<Map<String, String?>> = refuse()
        override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> = refuse()
        override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> = refuse()
    }

    @Test
    fun roomStoreTransactionsAreSerializable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "serializability-test.db"
        context.deleteDatabase(name)
        val db = SoloDatabase.open(context, name)
        try {
            EnvRegistrySerializabilityContract.assertSerializable(
                RoomEngineStore(db),
                EngineFactory { store, clock -> MissionEngine(store, clock, NoScripts, zone = ZoneOffset.UTC) },
            )
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
