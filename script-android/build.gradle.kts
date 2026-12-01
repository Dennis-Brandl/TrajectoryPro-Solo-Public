plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.trajectorypro.solo.script.android"
    compileSdk = 36

    // The library modules' test APKs default to targetSdk = minSdk (26), which makes API 37 show a
    // "built for an older version of Android" dialog that blocks instrumented runs.
    testOptions {
        targetSdk = 36
    }

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":engine"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.javascriptengine)
    implementation(libs.quickjs.kt.android)

    androidTestImplementation(testFixtures(project(":engine")))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
