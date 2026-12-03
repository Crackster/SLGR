# SLGR

**Synchronized video, sensor and GPS logging for Android.**

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white)
[![Latest release](https://img.shields.io/github/v/release/Crackster/SLGR)](https://github.com/Crackster/SLGR/releases/latest)

SLGR records video, motion sensors, GPS, sound and more on one common clock, so every video frame
can be matched exactly to the sensor data around it. Recordings are saved as open, documented files
(MP4, CSV, JSON and others) that load directly into Python, MATLAB, Excel or GIS tools.
No account, no cloud, no tracking.

<p align="center">
  <img src="docs/screenshots/logger.png" width="200" alt="Logger page with a live plot of the compass">
  <img src="docs/screenshots/recording.png" width="200" alt="Logger page during a recording">
  <img src="docs/screenshots/sensors.png" width="200" alt="Live cards of the sensors">
  <img src="docs/screenshots/profiles.png" width="200" alt="Profiles and settings">
</p>

## Features

- **One clock for everything:** every video frame, sensor sample, GPS fix and marker carries a nanosecond timestamp on the same time base
- **All phone sensors:** accelerometer, gyroscope, magnetometer and every other sensor the phone reports, up to the fastest rate the hardware allows
- **Camera:** video (MP4, MKV or WebM with H.264, H.265, AV1 or VP9) or timed photos (JPEG, PNG, WebP, HEIC), rear or front camera
- **More sources:** microphone, GPS and network location, nearby WiFi and Bluetooth devices, battery and network state, Bluetooth sensors (RuuviTag, Xiaomi, BTHome, heart rate, cycling)
- **Markers:** label events with the volume key, on-screen buttons or automatic rules
- **Live view and replay:** live values and plots while recording; finished recordings play back with video, sound, route and plots in sync
- **Export:** CSV, JSON, SQLite, Excel, KML, GPX and GeoJSON, or download over WiFi from a built-in file server
- **Streaming (optional):** live data to your own HTTP server or MQTT broker
- **Profiles:** share a complete recording setup as a file or QR code
- Records with the screen off; dark and light theme; phones and tablets

## Privacy

- No account, no ads and no analytics. SLGR has no server of its own and never sends anything to the developer.
- Recordings stay on the phone until you share them, or until you enable a stream to an address you enter yourself.
- Android cloud backup is disabled for SLGR.

## Installation

SLGR runs on any phone with **Android 10 or newer**.

1. Download the latest APK from the [Releases page](https://github.com/Crackster/SLGR/releases).
2. Open it on the phone. Android asks once to allow installs from your browser or file manager.
3. Grant the permissions SLGR asks for (camera, location, notifications). Others are only requested when you enable a feature that needs them.

Updates install over the previous version and keep your recordings.

To record with the screen off, answer **Allow** when SLGR asks about battery optimization. Some
manufacturers stop background apps regardless; see the [usage guide](docs/usage.md#background-recording)
or [dontkillmyapp.com](https://dontkillmyapp.com).

## Quick start

1. Tap **Sensors** to choose what to record, and **Rear** / **Front** to choose the camera.
2. Press **START**.
3. Press **volume down** or tap **Marker** to mark an event. The volume key also works with the screen off.
4. Use **Pause** and **Resume** as needed. Nothing is written while paused.
5. Press **STOP**. The recording appears under **Recordings**, where you can view, share or export it.

Tap the camera preview to show a live plot of any sensor instead of the picture.

## Output

Each recording is a folder named `session_YYYYMMDD_HHMMSS`:

| File | Content |
|---|---|
| `video.mp4` | Video without sound |
| `frames.csv` | Capture time of every video frame |
| `imu.csv` | Accelerometer, gyroscope and other three-axis sensors |
| `other_sensors.csv` | All other selected sensors |
| `gps.csv` | GPS fixes |
| `events.csv` | Markers and pauses |
| `audio.wav` or `audio.aac`, `loudness.csv` | Sound, if enabled |
| `photos/`, `photos.csv` | Photos, when recording photos instead of video |
| `session.json` | Phone, settings, measured rates and clock information |

All timestamps (`t_ns`) are nanoseconds on one clock. To convert them to UTC, add
`elapsed_to_utc_offset_ns` from `session.json`:

```python
import json
import pandas as pd

info = json.load(open("session.json"))
imu = pd.read_csv("imu.csv")
imu["utc"] = pd.to_datetime(imu["t_ns"] + info["elapsed_to_utc_offset_ns"], unit="ns", utc=True)
accel = imu[imu["sensor_type"] == "accel"]
```

Every file and column is described in [docs/data-format.md](docs/data-format.md).

## File formats

| | Formats |
|---|---|
| Video | MP4, MKV, WebM (H.264, H.265, AV1, VP9 or VP8, depending on the phone) |
| Photos | JPEG, PNG, WebP, HEIC |
| Sensor data | CSV, TSV, JSON Lines, Excel |
| Export | Zip, CSV (per sensor or combined on a common time grid), JSON, SQLite, Excel, KML, GPX, GeoJSON |

Data is written line by line while recording, so a crash or an empty battery loses at most the last
line. With Excel selected, SLGR records CSV and creates `session.xlsx` when the recording stops.

## Documentation

| Guide | Contents |
|---|---|
| [Usage](docs/usage.md) | The app's pages, recording, viewing and sharing recordings, file server, background recording, phone differences |
| [Settings](docs/settings.md) | All settings, rules, remote control, profiles, time server |
| [Streaming](docs/streaming.md) | HTTP and MQTT streaming, Bluetooth sensors, Meshtastic, other phones |
| [Data format](docs/data-format.md) | Every output file and column, timing, `session.json` |
| [Development](docs/development.md) | Building, release signing, installing with adb, source overview |

## Building from source

Requires Android Studio, or the Android SDK with JDK 17 or newer.

```bash
./gradlew assembleDebug        # APK in app/build/outputs/apk/debug/
```

On Windows, use `gradlew.bat`. Release builds are described in [docs/development.md](docs/development.md).

## Contributing

Issues and pull requests are welcome. When reporting a bug, include the phone model, the Android
version and, if useful, `session.json`. Please do not attach complete recordings: issues are public,
and recordings can reveal locations and people.

Every change must:

- work on any phone with Android 10 or newer, detecting capabilities at runtime instead of assuming a model;
- never send data anywhere the user has not configured.

## License

Copyright (C) 2026 Crackster. SLGR is free software under the [GNU General Public License v3.0](LICENSE).
Recordings you make with SLGR are yours; the license does not apply to them.

## Acknowledgements

Icons from Google's Material Icons (Apache License 2.0). Libraries: AndroidX (CameraX, Media3, Core,
Lifecycle, HeifWriter) and ZXing (Apache License 2.0), Eclipse Paho (EPL 2.0 / EDL 1.0), Mozilla Rhino
(MPL 2.0). Town names from [GeoNames](https://www.geonames.org/) (CC BY 4.0).
