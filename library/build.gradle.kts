plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // api: the import API exposes engine types (ValidationResult, EnvImportResult).
    api(project(":engine"))
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    // The shared, JUnit-free test kit (synthetic ZIPs, in-memory staging, store contract) that
    // the device suite reads too: no JUnit here.
    testFixturesImplementation(libs.kotlinx.serialization.json)
    testFixturesImplementation(libs.kotlinx.coroutines.core)

    testImplementation(testFixtures(project(":engine")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
