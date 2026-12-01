package com.trajectorypro.solo.engine.testkit

/**
 * JUnit-free assertions for the shared test kit, so the same checks run under JUnit 5 on the JVM
 * and under the device's instrumentation runner. Both throw [AssertionError].
 */
fun check(condition: Boolean, message: () -> String) {
    if (!condition) throw AssertionError(message())
}

fun <T> checkEquals(expected: T, actual: T, what: String) {
    if (expected != actual) throw AssertionError("$what: expected <$expected>, got <$actual>")
}
