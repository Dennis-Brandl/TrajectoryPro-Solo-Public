package com.trajectorypro.solo.scheduling.store

import com.trajectorypro.solo.scheduling.ScheduleStoreContract
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/** [ScheduleStoreContract] against [InMemoryScheduleStore] (the Room store runs the same cases on the device). */
class InMemoryScheduleStoreTest {
    @TestFactory
    fun contract(): List<DynamicTest> =
        ScheduleStoreContract.cases { InMemoryScheduleStore() }.map { (name, case) -> DynamicTest.dynamicTest(name) { case() } }
}
