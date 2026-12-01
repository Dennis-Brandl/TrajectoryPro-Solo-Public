plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // Pure JVM: main uses only kotlin-stdlib, kotlinx-serialization-json and java.time / java.security.
    api(libs.kotlinx.serialization.json)

    // The shared, JUnit-free test kit (store contract) that the device suite reads too: no JUnit here.
    testFixturesImplementation(libs.kotlinx.serialization.json)

    // Tests drive real runs on the engine (EngineAdapter); main never depends on :engine.
    testImplementation(project(":engine"))
    testImplementation(testFixtures(project(":engine")))
    // A real JavaScript runner for the one test that needs a script to throw (errored endings).
    testImplementation(project(":script-graal"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
