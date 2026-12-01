plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.jsoup)

    // The shared, JUnit-free test kit (corpus + reference goldens) that the Compose module's
    // device suite reads too: no JUnit here.
    testFixturesImplementation(libs.kotlinx.serialization.json)

    testImplementation(testFixtures(project(":formkit-core")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
