package com.trajectorypro.solo.data

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.testkit.StoreContract
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Every [StoreContract] case against [RoomEngineStore], each on its own fresh in-memory [SoloDatabase]. */
@RunWith(Parameterized::class)
class RoomStoreContractTest(private val name: String) {
    private val opened = mutableListOf<SoloDatabase>()

    private fun newStore(): EngineStore {
        val db = SoloDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
        opened += db
        return RoomEngineStore(db)
    }

    @After
    fun close() = opened.forEach { it.close() }

    @Test
    fun contractCase() {
        StoreContract.cases(::newStore).single { it.first == name }.second()
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun names(): List<String> = StoreContract.cases { error("names only") }.map { it.first }
    }
}
