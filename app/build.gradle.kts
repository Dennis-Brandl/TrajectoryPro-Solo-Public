import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The version: `solo.versionName` in gradle.properties, N.N.N.
val soloVersionName: String = providers.gradleProperty("solo.versionName").get()
val soloVersionCode: Int = run {
    val parts = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(soloVersionName)?.groupValues?.drop(1)?.map(String::toInt)
        ?: throw GradleException("solo.versionName must be N.N.N, not \"$soloVersionName\"")
    require(parts[1] < 100 && parts[2] < 100) { "solo.versionName minor and patch must be below 100" }
    parts[0] * 10000 + parts[1] * 100 + parts[2]
}

// Release signing reads the git-ignored keystore.properties; without it the release build is unsigned.
// A relative storeFile is read from the repo root (where keystore.properties lives), not from app/.
val keystoreFile = rootProject.file("keystore.properties")
val keystore: Properties? = keystoreFile.takeIf { it.exists() }?.let { f -> Properties().apply { f.inputStream().use(::load) } }
val keystoreMissingKeys: List<String> = keystore?.let { p ->
    listOf("storeFile", "storePassword", "keyAlias", "keyPassword").filter { p.getProperty(it).isNullOrBlank() }
} ?: emptyList()
val keystoreStoreFile: File? = keystore?.getProperty("storeFile")?.takeIf { it.isNotBlank() }?.let { rootProject.file(it) }
val keystoreUsable = keystore != null && keystoreMissingKeys.isEmpty() && keystoreStoreFile?.isFile == true

// Only a build that makes a release output reports signing problems; debug builds and tests stay quiet.
gradle.taskGraph.whenReady {
    if (allTasks.none { it.project == project && it.name.contains("Release") }) return@whenReady
    when {
        keystore == null ->
            logger.warn("keystore.properties not found: the release build is unsigned. See BUILD_WITH_ANDROID_STUDIO.md.")
        keystoreMissingKeys.isNotEmpty() -> throw GradleException(
            "keystore.properties has no value for ${keystoreMissingKeys.joinToString(", ")}. See BUILD_WITH_ANDROID_STUDIO.md.",
        )
        keystoreStoreFile?.isFile != true -> throw GradleException(
            "keystore.properties storeFile not found: $keystoreStoreFile. See BUILD_WITH_ANDROID_STUDIO.md.",
        )
    }
}

android {
    namespace = "com.trajectorypro.solo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.trajectorypro.solo"
        minSdk = 26
        targetSdk = 36
        versionCode = soloVersionCode
        versionName = soloVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystore != null && keystoreUsable) {
            create("release") {
                storeFile = keystoreStoreFile
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            // R8 (Plan 9): proven by tools/release-smoke.sh on the emulator; keep rules in proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all { it.useJUnitPlatform() }
    }

    buildFeatures {
        compose = true
        buildConfig = true // BuildConfig.VERSION_NAME for the splash and About
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":data"))
    implementation(project(":library"))
    implementation(project(":scheduling"))
    implementation(project(":script-android"))
    implementation(project(":formkit"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.room.runtime) // SoloDatabase.close() (RoomDatabase supertype)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material.icons.core)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.datastore.preferences)
    debugImplementation(libs.kotlinx.serialization.json) // the form preview parses its asset

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)

    androidTestImplementation(testFixtures(project(":engine")))
    androidTestImplementation(testFixtures(project(":library")))
    androidTestImplementation(libs.kotlinx.serialization.json)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    // ui-test-junit4 brings espresso-core 3.5, which breaks on API 37 (see :formkit); 3.7 matches the runner.
    androidTestImplementation(libs.androidx.test.espresso.core)
    debugImplementation(libs.compose.ui.test.manifest)
}
