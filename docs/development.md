# Development

[Building](#building) ·
[Release builds](#release-builds) ·
[Installing with adb](#installing-with-adb) ·
[Source overview](#source-overview) ·
[Guidelines](#guidelines)

## Building

Requirements: Android Studio, or the Android SDK with JDK 17 or newer. Android Studio includes a
suitable JDK; to use it from a terminal on Windows:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
```

Open the project once in Android Studio so it writes the SDK location to `local.properties`, or set
`ANDROID_HOME` instead. Then:

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew lintDebug            # Android lint
```

On Windows, use `.\gradlew.bat` instead of `./gradlew`.

## Release builds

Android only installs an update signed with the same key as the installed app. Debug builds use a
key that differs between computers, so releases need a key of their own. Create it once in the
project folder (the name you enter is visible in every APK):

```powershell
& "C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe" -genkeypair -keystore slgr-release.jks -alias slgr -keyalg RSA -keysize 4096 -validity 10000
```

Then create `keystore.properties` next to it:

```properties
storeFile=slgr-release.jks
storePassword=your password
keyAlias=slgr
keyPassword=your password
```

Both files are excluded by `.gitignore`. Keep a backup: without them, the app can never be updated.

```bash
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk
```

Without `keystore.properties`, the release APK is built unsigned. Increase `versionCode` in
`app/build.gradle.kts` for every release. Switching an installed app from a debug to a release build
requires uninstalling it, which deletes its recordings: copy them first.

## Installing with adb

On the phone, open **Settings > About phone** and tap **Build number** seven times. Then enable
**USB debugging** in **Developer options**, connect the cable and confirm the prompt on the phone.

```powershell
adb devices                                                  # the phone must be listed as "device"
adb install -r app/build/outputs/apk/debug/app-debug.apk     # -r keeps the app's data
```

With several devices connected, select one with `adb -s <serial> ...`. `adb` is in the `platform-tools`
folder of the Android SDK.

Recordings are stored in `/sdcard/Android/data/io.github.crackster.slgr/files/sessions`.

## Source overview

All Kotlin sources are in `app/src/main/java/io/github/crackster/slgr/`.

| Area | Files |
|---|---|
| Screens | MainActivity.kt, Page.kt, RecordingsTab.kt, StreamsTab.kt, ProfilesTab.kt, SettingsPage.kt, PeersPage.kt, QrPage.kt, SensorCard.kt |
| Dialogs | RecordingsMenu.kt, RulesMenu.kt, BleMenu.kt, Ui.kt |
| Settings | Settings.kt, Rules.kt, Notes.kt, Profiles.kt |
| Recording | RecordingService.kt (start, stop, pause, `session.json`), RingBuffer.kt, LiveHub.kt, Derived.kt, Schema.kt |
| Timing | SessionClock.kt, ClockFixer.kt, NtpClock.kt |
| Sources | SensorLogger.kt, GpsLogger.kt, MicLogger.kt, RadioLogger.kt, DeviceLogger.kt, EventMarker.kt |
| Camera | VideoRecorder.kt, MkvMuxer.kt, PhotoLogger.kt, CameraChoice.kt, CameraOptions.kt, PreviewFeed.kt |
| Files | DataFile.kt, InfoFile.kt, SensorDb.kt, Json.kt |
| Viewing | PlotView.kt, LivePlot.kt, PlotLoader.kt, SessionViewer.kt, SessionPlayer.kt, TrackView.kt, RecordingIndex.kt, PlaceNames.kt |
| Sharing and export | SessionShare.kt, Exporter.kt, SortedTable.kt, Interpolator.kt, FileServer.kt, QrCode.kt |
| Streams | Streams.kt, Payload.kt, HttpPush.kt, RetryQueue.kt, MqttLink.kt, Net.kt |
| Bluetooth and radio | BleLogger.kt, BleLink.kt, BleParsers.kt, BleDecoder.kt, AesCcm.kt, Proto.kt, Peers.kt |
| Status | Status.kt |

## Guidelines

- **Any phone:** SLGR must work on any phone with Android 10 or newer. Detect capabilities at runtime;
  never assume a specific model.
- **No data without consent:** SLGR must never send data to an address the user has not configured.
- Pull requests should pass `./gradlew assembleDebug lintDebug`.
