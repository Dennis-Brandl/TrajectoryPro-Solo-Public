package com.trajectorypro.solo.engine.store

import com.trajectorypro.solo.engine.testkit.StoreContract
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/** [StoreContract] against [InMemoryEngineStore] (the Room store runs the same cases on the device). */
class InMemoryStoreContractTest {
    @TestFactory
    fun contract(): List<DynamicTest> =
        StoreContract.cases { InMemoryEngineStore() }.map { (name, case) -> DynamicTest.dynamicTest(name) { case() } }
}
