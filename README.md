# Mission Solo

Mission Solo is an Android app that runs TrajectoryPro workflows step by step, entirely on one phone or tablet. It is
the single-user, offline member of the TrajectoryPro family. Workflows made in TrajectoryPro Designer
(`.WFmasterX`, `.WFmaster`, `.WFlibX`) are imported into the app. Everything else happens on the device, with no
server or account: runs, forms, signatures, schedules, resources and history.

- Android 8.0 (API 26) or newer; built for API 36.
- Kotlin and Jetpack Compose.
- Copyright © 2026 Dennis L. Brandl. Licensed under the Apache License, Version 2.0 (see [LICENSE](LICENSE)).

## Rebuilding Mission Solo in Android Studio

To build your own APK for your own phone, step by step and without development experience, see
[BUILD_WITH_ANDROID_STUDIO.md](BUILD_WITH_ANDROID_STUDIO.md).

### What you need

| Tool | Version |
|---|---|
| Android Studio | Narwhal 3 Feature Drop (2025.1.3) or newer, for Android Gradle Plugin 8.13 |
| JDK | 17. Newer Android Studio versions bundle Java 21 or 25, which Gradle 8.14 cannot run on: set **Gradle JDK** to a 17 (Android Studio can download one) |
| Android SDK | Platform 36 (Android 16) and Build-Tools; Android Studio offers to install them |
| Gradle | 8.14.3; downloaded by the wrapper, nothing to install |

### Open and build

1. **File → Open** and choose the repository folder (`TrajectoryPro-Solo`, the one with `settings.gradle.kts`).
   Accept the Gradle sync. The first sync downloads Gradle and the libraries, which takes a few minutes.
2. If Android Studio asks for the SDK location, it writes `local.properties` (`sdk.dir=...`). That file is per
   computer: don't commit it.
3. Check **File → Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK** is a JDK 17.
4. To run on a device or emulator, pick the **app** run configuration and a device, then **Run ▶**. This installs
   the **debug** build.

The same from a terminal, in the repository folder (`gradlew.bat` on Windows):

```
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug           # install the debug build on the connected device
```

### Release build (signed)

The release build is shrunk with R8 and signed with the upload key. The key settings live in `keystore.properties`
in the repository folder, which is never committed:

```
storeFile=C:/Users/<you>/.android-keys/mission-solo-upload.jks
storePassword=...
keyAlias=upload
keyPassword=...
```

```
./gradlew :app:assembleRelease        # app/build/outputs/apk/release/app-release.apk  (sideloading)
./gradlew :app:bundleRelease          # app/build/outputs/bundle/release/app-release.aab (Google Play)
```

In Android Studio: **Build → Generate Signed App Bundle or APK**, or pick the `release` variant in **Build Variants**
and use **Build → Build App Bundle(s) / APK(s)**. Without `keystore.properties` the release build is unsigned (Gradle
warns). The version is `solo.versionName` in `gradle.properties`.

A release build is signed with a different key from a debug build. To swap one for the other on a device you must
first uninstall the app, which deletes its workflows, runs and history.

### Tests

```
./gradlew :engine:test :library:test :scheduling:test :app:testDebugUnitTest      # JVM tests
./gradlew connectedDebugAndroidTest                                               # device tests (emulator)
```

Run device tests on an emulator, not on a phone holding real data: they install the debug build, and some tests
clear its data.

### Modules

| Module | What it is |
|---|---|
| `engine` | The workflow engine, a Kotlin port of the TrajectoryPro Mission Engine. See [engine/CONFORMANCE.md](engine/CONFORMANCE.md) |
| `scheduling` | Schedules: masters, runtimes, recurrence, late starts |
| `library` | Importing packages, versions, categories. See [library/LIBRARY_CONFORMANCE.md](library/LIBRARY_CONFORMANCE.md) |
| `data` | The Room database |
| `formkit-core`, `formkit` | Step forms (the TrajectoryPro FormKit) in Compose |
| `script-android` | Running workflow scripts on Android (below) |
| `script-graal` | The same script contract on GraalJS, for the engine's JVM tests only (not in the app) |
| `app` | The Android app: screens, background work, notifications |

## The JavaScript sandbox (workflow scripts)

Workflows can contain **script steps** and **script expressions** written in JavaScript by the workflow designer.
Mission Solo never runs them in the app's own process with access to the app. Each script runs in an isolated
JavaScript engine that sees only the values the engine passes in, and returns only a value.

**Main engine: Jetpack JavaScriptSandbox** (`androidx.javascriptengine:javascriptengine` 1.1.1)

- V8 isolates in the sandboxed process that Android System WebView provides, separate from the app's process.
  Available when the device's WebView supports it, which is most devices with an up-to-date WebView.
- Scripts have no network, file, DOM or Android access.
- A fresh isolate for every evaluation, so nothing carries over from one script to the next.
- Limits per evaluation: 5 seconds, and 64 MB of heap where the WebView supports a heap limit. A runaway script is
  stopped. If the WebView can't stop a single isolate, the whole sandbox is closed and reconnected.
- One sandbox connection is shared by the whole app (the library allows one per process).
- Code: `script-android/.../SandboxScriptRunner.kt`.

**Fallback: QuickJS** (`io.github.dokar3:quickjs-kt-android` 1.0.15, QuickJS under the MIT License)

- Used only when the WebView does not offer JavaScriptSandbox. It is an embedded interpreter: a fresh runtime per
  evaluation, with the same 5 s and 64 MB limits.
- Differences from V8: error messages are worded the way QuickJS words them, and there is no `Intl`, so locale
  formatting uses QuickJS's built-ins.
- Code: `script-android/.../QuickJsScriptRunner.kt`.

**Choosing and failing**

- The engine is picked when the app starts (`ScriptRunners.create`).
- If neither engine can be created, the app still runs. A red banner says *Scripts can't run on this device*, and
  workflows with script steps stop at those steps.
- `ScriptRunners.describe` gives a one-line description of the engine in use, for diagnostics. It is not shown in
  Settings: the person running a workflow doesn't need it.

Both engines get the same wrapper:

- input sanitising;
- a shim that makes dates UTC whatever the device's time zone.

So scripts give the same results as in the TrajectoryPro Mission Engine (Node, time zone UTC). Neither engine
offers `require`, `fetch`, timers, files or network. See the script contract in
[docs/MISSION_ENGINE_SPEC.md](docs/MISSION_ENGINE_SPEC.md) section D.3, and `engine/CONFORMANCE.md`.

## More documentation

- [BUILD_WITH_ANDROID_STUDIO.md](BUILD_WITH_ANDROID_STUDIO.md): build and install your own APK, step by step
- [docs/release/PRIVACY_POLICY.md](docs/release/PRIVACY_POLICY.md): privacy policy

## Contact

Questions about Mission Solo: [TrajectoryPro.Mission.Suite@gmail.com](mailto:TrajectoryPro.Mission.Suite@gmail.com)
