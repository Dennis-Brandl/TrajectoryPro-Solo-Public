package com.trajectorypro.solo.data

import com.trajectorypro.solo.engine.testkit.ConformanceSuite
import org.junit.Assert.assertTrue
import org.junit.Test

class SmokeInstrumentedTest {
    @Test
    fun conformanceFixturesArePackagedOnDevice() {
        assertTrue(ConformanceSuite.load("execution").isNotEmpty())
    }
}
