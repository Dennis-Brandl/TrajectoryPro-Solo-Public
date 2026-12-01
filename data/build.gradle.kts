plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.trajectorypro.solo.data"
    compileSdk = 36

    // The library modules' test APKs default to targetSdk = minSdk (26), which makes API 37 show a
    // "built for an older version of Android" dialog that blocks instrumented runs.
    testOptions {
        targetSdk = 36
    }

    // MigrationTestHelper reads the exported schemas (schemas/<db class>/N.json) from the test APK assets.
    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")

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

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":library"))
    implementation(project(":scheduling"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    androidTestImplementation(testFixtures(project(":engine")))
    androidTestImplementation(testFixtures(project(":library")))
    androidTestImplementation(testFixtures(project(":scheduling")))
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
