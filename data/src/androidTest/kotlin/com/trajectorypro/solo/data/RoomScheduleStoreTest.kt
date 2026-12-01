package com.trajectorypro.solo.data

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.schedule.RoomScheduleStore
import com.trajectorypro.solo.scheduling.ScheduleStoreContract
import com.trajectorypro.solo.scheduling.store.ScheduleStore
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Every [ScheduleStoreContract] case against [RoomScheduleStore], each on its own fresh in-memory [SoloDatabase]. */
@RunWith(Parameterized::class)
class RoomScheduleStoreTest(private val name: String) {
    private val opened = mutableListOf<SoloDatabase>()

    private fun newStore(): ScheduleStore {
        val db = SoloDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
        opened += db
        return RoomScheduleStore(db)
    }

    @After
    fun close() = opened.forEach { it.close() }

    @Test
    fun contractCase() {
        ScheduleStoreContract.cases(::newStore).single { it.first == name }.second()
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun names(): List<String> = ScheduleStoreContract.cases { error("names only") }.map { it.first }
    }
}
