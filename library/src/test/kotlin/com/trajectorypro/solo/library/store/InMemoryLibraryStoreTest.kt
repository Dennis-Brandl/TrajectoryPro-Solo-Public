package com.trajectorypro.solo.library.store

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/** [LibraryStoreContract] against [InMemoryLibraryStore] (the Room store runs the same cases on the device). */
class InMemoryLibraryStoreTest {
    @TestFactory
    fun contract(): List<DynamicTest> =
        LibraryStoreContract.cases { InMemoryLibraryStore() }.map { (name, case) -> DynamicTest.dynamicTest(name) { case() } }
}
