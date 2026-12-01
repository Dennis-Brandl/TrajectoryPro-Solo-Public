package com.trajectorypro.solo.data

import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.library.RoomLibraryStore
import com.trajectorypro.solo.library.store.LibraryStore
import com.trajectorypro.solo.library.store.LibraryStoreContract
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Every [LibraryStoreContract] case against [RoomLibraryStore], each on its own fresh in-memory [SoloDatabase]. */
@RunWith(Parameterized::class)
class RoomLibraryStoreTest(private val name: String) {
    private val opened = mutableListOf<SoloDatabase>()

    private fun newStore(): LibraryStore {
        val db = SoloDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
        opened += db
        return RoomLibraryStore(db)
    }

    @After
    fun close() = opened.forEach { it.close() }

    @Test
    fun contractCase() {
        LibraryStoreContract.cases(::newStore).single { it.first == name }.second()
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun names(): List<String> = LibraryStoreContract.cases { error("names only") }.map { it.first }
    }
}
