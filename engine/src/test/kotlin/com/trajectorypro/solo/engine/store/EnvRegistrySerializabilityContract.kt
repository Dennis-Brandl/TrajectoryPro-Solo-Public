package com.trajectorypro.solo.engine.store

import com.trajectorypro.solo.engine.conformance.ExecutionConformanceTest
import org.junit.jupiter.api.Test
import com.trajectorypro.solo.engine.testkit.EnvRegistrySerializabilityContract as Contract

/** The shared [Contract] (store transaction serializability) against the in-memory store. */
class EnvRegistrySerializabilityContract {
    @Test
    fun inMemoryStoreTransactionsAreSerializable() =
        Contract.assertSerializable(InMemoryEngineStore(), ExecutionConformanceTest.JVM_ENGINES)
}
