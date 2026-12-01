plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.trajectorypro.solo.formkit.ui"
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

    buildFeatures {
        compose = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // The public API takes core types (StepFormState, FormDocument, Tier), so hosts see them too.
    api(project(":formkit-core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    // ExposedDropdownMenuBox for the dropdown and combobox input modes.
    implementation(libs.compose.material3)
    // Media blocks: Coil for images and posters, Media3 for direct video (created only on tap).
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)

    // The corpus (kitchen sink) lives in :formkit-core's JUnit-free test fixtures; its resources
    // travel inside the fixtures jar into the test APK, as :engine's do for :data and :app.
    androidTestImplementation(testFixtures(project(":formkit-core")))
    androidTestImplementation(libs.kotlinx.serialization.json)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // ui-test-junit4 brings espresso-core 3.5, whose idling calls InputManager.getInstance(), gone on
    // API 37 (NoSuchMethodException on the test emulator); 3.7 matches the androidx.test 1.7 runner.
    androidTestImplementation(libs.androidx.test.espresso.core)
    debugImplementation(libs.compose.ui.test.manifest)
}
