# Build Mission Solo yourself with Android Studio

This guide is for people who want to build their own copy of the Mission Solo app (the `.apk` file) from its source
code and install it on their own phone or tablet. No programming is needed: you open the project, click through a
wizard, and copy one file to the phone.

Why build it yourself? Work phones often allow only apps from approved sources. A build you made from source code you
can inspect (or your IT department can inspect) is often easier to get approved than a file downloaded from someone
else. Building it yourself **does not get around your company's device rules**. If the phone blocks apps from outside
the store, see [Installing on a managed work phone](#installing-on-a-managed-work-phone) and talk to your IT
department first.

About one hour the first time, most of it waiting for downloads. Later builds take a few minutes.

## 1. What you need

| What | Notes |
|---|---|
| A computer | Windows 10/11, macOS or Linux, 16 GB memory recommended, about 15 GB free disk space |
| Android Studio | Free, from <https://developer.android.com/studio>. Narwhal 3 Feature Drop (2025.1.3) or newer |
| Internet access | The first build downloads about 3 GB of tools and libraries (see [Company networks](#company-networks-and-proxies)) |
| A USB cable (optional) | Only if you want to install from Android Studio instead of copying the file |
| The phone | Android 8.0 or newer |

Android Studio brings or downloads everything else: the Java runtime (JDK 17), the Android SDK and Gradle (the build
tool). You don't install those separately.

## 2. Get the source code

The source code is on GitHub: <https://github.com/Dennis-Brandl/TrajectoryPro-Solo-Public>

Use a **released version**, not whatever is newest on the main branch:

1. On the GitHub page, click **Releases** (right side) and open the newest release, for example `v1.1.2`.
2. Under **Assets**, download **Source code (zip)**.
3. Unzip it to a short folder path with no spaces, for example `C:\Builds\MissionSolo` on Windows or
   `~/Builds/MissionSolo` on a Mac. Long or deep Windows paths can break the build.

If you use Git you can instead run `git clone --branch v1.1.2 https://github.com/Dennis-Brandl/TrajectoryPro-Solo-Public.git`.

## 3. Install Android Studio

1. Download and run the installer from <https://developer.android.com/studio>.
2. On first start, choose **Standard** setup and accept the licenses. It downloads the Android SDK; wait for it to
   finish.

## 4. Open the project

1. In Android Studio choose **File → Open** (or **Open** on the welcome screen).
2. Pick the unzipped folder: the one that contains `settings.gradle.kts`, `app` and `gradlew`. Click **OK**.
3. If asked, click **Trust Project**.
4. Android Studio now "syncs" the project. **The first sync will probably fail** with a short error such as `25.0.4`
   or `21.0.8`. That is expected: new Android Studio versions run the build with a newer Java than this project's build
   tool supports. Fix it once:
   1. Open **File → Settings → Build, Execution, Deployment → Build Tools → Gradle** (on a Mac:
      **Android Studio → Settings → Build, Execution, Deployment → Build Tools → Gradle**).
   2. At **Gradle JDK**, open the list. If it has an entry with version **17**, pick it. Otherwise choose
      **Download JDK…**, set **Version** to **17** and **Vendor** to **Eclipse Temurin** (any vendor works), and click
      **Download**.
   3. Click **OK**, then **File → Sync Project with Gradle Files**.
5. The sync downloads Gradle and the libraries. The progress bar is at the bottom right. The first time this takes 5
   to 20 minutes. Wait until it says the sync finished.
6. If a yellow bar offers to install a missing SDK platform (Android 16, API 36) or build tools, click the link and
   accept. Then sync again: **File → Sync Project with Gradle Files**.

Do not accept offers to "upgrade" the Android Gradle Plugin or Kotlin. The project is tested with the versions it
names.

## 5. Make your signing key (once)

Android installs only apps that carry a digital signature. You make your own signing key once and keep it. **Every
later update must be signed with the same key**, otherwise the phone refuses the update and you would have to
uninstall the app, which deletes all its workflows, runs and history.

1. Choose **Build → Generate Signed App Bundle or APK…**
2. Select **APK** and click **Next**.
3. Under **Key store path**, click **Create new…** and fill in:
   - **Key store path:** a place outside the project folder, for example `C:\Users\<you>\keys\mission-solo.jks`.
   - **Password** and **Confirm:** a password for the file.
   - **Alias:** `mission-solo`
   - **Password** (key): you can use the same password.
   - **Validity (years):** `25`
   - **Certificate:** at least your name or your organization.
4. Click **OK**. You are back in the wizard with the key filled in. Keep this window open and go on to step 6.

**Back up the `.jks` file and its passwords together** (for example in your password manager). If you lose it you
cannot update the app without losing its data.

## 6. Build the APK

In the same wizard:

1. Tick **Remember passwords** if you want, and click **Next**.
2. Choose the **release** build variant and click **Create**.
3. Wait for the build. The first one takes several minutes. When it is done a message says
   **Generate Signed APK: APK(s) generated successfully**. Click **locate** in that message.

The file is `app/release/app-release.apk` in the project folder. That is the app.

You may see the line `keystore.properties not found: the release build is unsigned` in the build output. You can ignore
it: it is meant for the project's own release process. The wizard signs the APK with your key.

**Next time** (a new version): download and unzip the new source code, open it, and run **Build → Generate Signed App
Bundle or APK…** again with **Choose existing…** and the same `.jks` file and alias.

## 7. Install on the phone

Pick one way.

**Copy the file (no cable setup):**

1. Copy `app-release.apk` to the phone (USB file transfer, email to yourself, or a cloud drive).
2. On the phone, open the file from **Files** (or **Downloads**) and tap **Install**.
3. If Android says the app that opened the file is not allowed to install unknown apps, tap **Settings**, turn on
   **Allow from this source**, and go back. You can turn it off again afterwards.

**With a USB cable from Android Studio:**

1. On the phone, turn on **Developer options** (Settings → About phone → tap **Build number** seven times) and then
   **USB debugging** in Settings → System → Developer options.
2. Connect the phone, allow the computer when the phone asks.
3. Drag `app-release.apk` from your computer onto the phone shown in **Running Devices**, or in a terminal in the
   project folder run `adb install -r app/release/app-release.apk`.

Open **Mission Solo** from the app list. To install a later version over it, keep your data and use the same key:
install the new APK the same way; Android updates the app in place.

## Installing on a managed work phone

A work phone is often managed by your company (a "work profile", Intune, Workspace ONE and similar). The company may
block installing apps that do not come from its app store. Building the app yourself does not change that. Options,
best first:

1. **Ask IT to deploy it.** Give them the source code link, this guide and your APK (or let them build it). Most device
   management tools can push an APK to managed phones, or publish it as a private app in Managed Google Play.
2. **Personal profile.** On a phone with a work profile, the personal side often still allows installing your own APK.
   Mission Solo keeps everything on the device and needs no company account, so it can run there; check your
   company's rules before putting work data on the personal side.
3. **A separate device.** A spare phone or tablet that is not managed.

What IT usually wants to know:

- The app needs no account and no server. It keeps its workflows, runs and history on the device, and the developer
  receives no data from it: no analytics, no crash reporting (see `docs/release/PRIVACY_POLICY.md`).
- It uses the network only for pictures and videos a workflow links to by web address, and for the phone's own speech
  service when the operator dictates into a field.
- Permissions: notifications (a step is waiting), microphone (dictation, only when the operator taps the microphone),
  internet and network state (linked media, speech service), exact alarms (scheduled workflows start on time, only if
  the user turns it on), start at boot (re-arm schedules), wake lock and a foreground service (timed steps stay on
  time while the phone sleeps).
- It is open source under the Apache License 2.0.

## Company networks and proxies

The first sync downloads from these addresses. If your network blocks them, ask IT to allow them or build on another
network:

- `services.gradle.org` and `downloads.gradle.org` (Gradle)
- `dl.google.com` and `maven.google.com` (Android tools and libraries)
- `repo.maven.apache.org` (Maven Central libraries)
- `plugins.gradle.org` (Gradle plugins)

Behind a proxy, set it in **File → Settings → Appearance & Behavior → System Settings → HTTP Proxy** (on a Mac:
**Android Studio → Settings**). When Android Studio asks whether Gradle should use the same proxy, say yes.

## When something goes wrong

| Problem | What to do |
|---|---|
| Sync fails with only a version number (`25.0.4`, `21.0.8`), "Unsupported class file major version", or "Cannot find a Java installation matching languageVersion=17" | Gradle JDK must be **17**: see step 4 of [Open the project](#4-open-the-project) |
| "SDK location not found" or "Failed to find target android-36" | **Tools → SDK Manager** → **SDK Platforms**: tick **Android 16 (API 36)**; **SDK Tools**: tick **Android SDK Build-Tools**; Apply, then sync |
| Download or "Could not resolve" errors | A network block or proxy; see [Company networks](#company-networks-and-proxies) |
| Build fails with "path too long" or file-not-found errors on Windows | Move the folder to a short path like `C:\Builds\MissionSolo` and open it again |
| Phone says **App not installed** or "package conflicts with an existing package" | A Mission Solo built with a different key is already installed (for example the official download). Uninstall it first. **This deletes its data.** |
| Phone says "blocked by your administrator" | The device is managed; see [Installing on a managed work phone](#installing-on-a-managed-work-phone) |
| Out of memory during the build | Close other programs; the build needs about 4 GB of memory |

## For developers

The same build from a terminal in the project folder (`gradlew.bat` on Windows). `JAVA_HOME` must point at a JDK 17:
Gradle 8.14 does not run on Java 25, and every module compiles with a Java 17 toolchain.

```
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk, signed with your computer's debug key
```

A debug build is larger and slower, and its key is specific to your computer (`~/.android/debug.keystore`), so you can
only update it from that same computer. For a signed release build from the terminal, create `keystore.properties` in
the project folder (never commit it):

```
storeFile=C:/Users/<you>/keys/mission-solo.jks
storePassword=...
keyAlias=mission-solo
keyPassword=...
```

then run `./gradlew :app:assembleRelease`. The APK is `app/build/outputs/apk/release/app-release.apk`. A relative
`storeFile` is read from the project folder.
