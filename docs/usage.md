# Usage

[Pages](#pages) ·
[Recording](#recording) ·
[Viewing and sharing](#viewing-and-sharing) ·
[Copying to a PC](#copying-to-a-pc) ·
[Before you share recordings](#before-you-share-recordings) ·
[Background recording](#background-recording) ·
[Different phones](#different-phones) ·
[Limitations](#limitations)

## Pages

| Page | Content |
|---|---|
| **Logger** | Camera preview, START, and one live card per sensor (switch, rate, value, small plot). Before START the tiles show what will be recorded; during a recording they show time, speed, GPS, sample rate and free storage |
| **Recordings** | Search, sort, view, share and export recordings. WiFi file server. Offline map |
| **Streams & rules** | Your servers, Bluetooth sensors, Meshtastic, other phones, rules |
| **Profiles & settings** | All settings, profiles, time server, privacy |

A page opened on top of a tab (settings, a recording) has a back arrow; the back gesture or a tap on
the open tab also returns. While a recording runs, a red dot on the Logger tab shows it on every page.

## Recording

1. **Aim the camera** using the preview. *No preview* means no picture is arriving. *Recording, but
   no live picture* means the phone cannot show and record at the same time; the video is still
   recorded. The line above the main button summarizes what START will record.
2. **Choose sensors** with **Sensors**. Accelerometer, linear acceleration and gyroscope are selected
   by default. Sensors that fire only once are not listed, and step and heart sensors only appear
   when enabled in the settings. **Rear** / **Front** switches the camera (hidden if there is no front
   camera); the front picture is not mirrored. All choices are remembered and locked while recording.
3. **Press START** and wait for a GPS fix if you need positions.
4. **Mark events** with **volume down** or a Bluetooth play/pause button. The phone vibrates briefly.
   This also works with the screen off. Alternatively, tap **Marker** and choose or type a label; its
   time is the moment you tapped. Markers are ignored while paused.
5. **Pause / Resume** from the screen or the notification. Data captured during a pause is not
   written. The recording time and the video skip pauses; `t_ns` does not.
6. **Press STOP** and wait until the button shows START again.

**Live plot:** tap the preview and choose a sensor, before or during a recording. Calculated values
appear as they are recorded: *Orientation and compass* as yaw, pitch, roll and heading in degrees,
*Relative altitude* in metres.

The preview keeps the camera on while SLGR is open. Leave the app to switch it off.

**Storage:** about 5.5 GB per hour of 1080p video. SLGR warns below 1 GB free and stops a recording
by itself below 300 MB.

## Viewing and sharing

The **Recordings** page lists all recordings. Search matches names, tags, places (the nearest town,
from a list inside the app) and sensors. Tap a recording to:

- **View** it: video or photos, sound, route and plots on one shared timeline, with the markers.
  Pinch to zoom; short peaks stay visible however long the recording is. The route is drawn on a grid
  or on an offline map you import (an `.mbtiles` file with PNG or JPEG tiles). SLGR never downloads maps.
- **Share or export** it in one of the formats below. SLGR prepares the file and opens Android's
  share menu. Keep SLGR open meanwhile; starting a recording cancels it.
- Give it a **name, tags and a note**.
- **Delete** it.

| Export format | Content |
|---|---|
| Zip | All files unchanged |
| Zip without media | Without video, photos and sound |
| Zipped CSV | One CSV per sensor, `Metadata.csv`, `Annotations.csv`, plus video, photos and sound |
| Combined CSV | One table with one row per time step (5 to 1000 ms). Each sensor is averaged, or its maximum, minimum, median or linear interpolation is used. Without WiFi and Bluetooth |
| JSON | All samples in one list, sorted by time |
| JSON per table, SQLite, Excel | One table, sheet or list per sensor file. SQLite has an index on `time` |
| KML | Route with time and markers, for Google Earth and other maps |
| GPX | Route with altitude and time, markers as waypoints, for GPS apps |
| GeoJSON | Route as a line, markers as points with label and time, for GIS tools |

Exports add the time columns `time` (UTC in ns, corrected by the time server if measured) and
`seconds_elapsed` (since START), next to the original `t_ns`. A readable `time_text` column (UTC or
local time) can be enabled in **Settings > Export**. Excel keeps only 15 significant digits, so long
numbers are stored as text there. The original files are never changed.

**WiFi file server:** *Start the file server* shows an address, a 6-digit code and a QR code. Open the
address in a browser on a computer in the same WiFi to download recordings in any format. The server
only hands out files, stops when you leave SLGR, and is not encrypted: use it only on a network you trust.

Video uses about 90 MB per minute at 1080p. For large recordings, a cable or the file server is
faster than mail or Bluetooth.

## Copying to a PC

With USB debugging enabled (see [Development](development.md#installing-with-adb)):

```powershell
adb pull /sdcard/Android/data/io.github.crackster.slgr/files/sessions .
```

Uninstalling SLGR deletes the recordings on the phone, so copy them first.

## Before you share recordings

A recording can say a lot about you and other people. Check before you pass it on:

- `gps.csv` shows where you were, often including your home. Start and stop away from it, or delete those rows.
- The video can show faces, licence plates and places. Hiding the coordinates does not hide the place.
  If you cut the video, cut the same rows in `frames.csv`.
- `session.json` contains the phone model and the exact date and time.
- Sound files can contain conversations.
- `wifi.csv`, `bluetooth.csv` and `ble.csv` contain the names and addresses of other people's devices,
  and reveal the place even without coordinates.
- `notes.json` and the labels in `events.csv` contain what you typed.

## Background recording

SLGR records in a foreground service and keeps running with the screen off. Grant the camera,
location (precise, while using the app) and notification permissions, and answer **Allow** when asked
about battery optimization.

Many manufacturers stop background apps anyway. Allow SLGR in the manufacturer's battery settings
(menu names vary between versions; [dontkillmyapp.com](https://dontkillmyapp.com) has details):

| Manufacturer | Setting |
|---|---|
| Huawei, Honor | Battery > App launch > SLGR: manage manually, allow all three options |
| Xiaomi, Redmi, POCO | App info > Battery saver: No restrictions; Autostart: on |
| Samsung | Battery > Background usage limits > Never sleeping apps: add SLGR |
| OnePlus, OPPO, realme, vivo | App info > Battery: allow background activity; auto-launch: on |
| Google Pixel and similar | App info > Battery: Unrestricted |

## Different phones

| Difference | What SLGR does |
|---|---|
| Available sensors | Lists only what the phone reports. A missing sensor is simply absent from the files |
| Sensor rate | Uses the rate you choose, up to the fastest one available. The measured rate is in `session.json` |
| Picture size or frame rate not supported | Uses the next smaller one. The actual values are in `session.json` (`video`) |
| Preview and recording at the same time not supported | Records without a live preview |
| Sensor and camera clocks | Detected and converted on each phone (`clock_base`) |
| No front camera | The camera button is hidden |

Test each new phone before relying on it: record two minutes, one of them with the screen off, set a
few markers, then check `session.json`:

- `finished` is `true`, and the duration and number of events are right
- `video.measured_fps` is close to the requested rate (some phones deliver fewer frames at 1080p; 720p then reaches the full rate)
- the accelerometer rate (`measured_rate_hz`) is high enough for your purpose
- no `clock_base` is `unknown_aligned_to_arrival`

When combining data from several phone models, keep in mind that sensor rates, noise, camera angle
and colours differ. `device_model` in `session.json` identifies the phone; resample sensor data to a
common rate before comparing.

## Limitations

- No cloud storage, accounts, hosted studies or online maps: these would require a third-party server.
- A recording cannot start automatically after a reboot or by MQTT, because Android does not allow
  background apps to open the camera or location.
- Not supported: iPhone, smartwatches and headphones as sensors, depth images, other languages.
