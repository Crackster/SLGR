# Settings

[All settings](#all-settings) ·
[Sensor rates](#sensor-rates) ·
[Rules](#rules) ·
[Remote control](#remote-control) ·
[Profiles](#profiles) ·
[Time server](#time-server-ntp)

The gear icon on the Logger page, or *All settings* on the Profiles page, opens the settings. Settings
are saved, locked while recording, and stored in `session.json` (`settings`) with every recording.

Where a setting allows it, **Custom ...** at the end of its list lets you enter your own value (for
example frames per second or the photo interval). A comma works as a decimal separator.

## All settings

The first value is the default.

### Camera

| Setting | Values | Notes |
|---|---|---|
| Record | Video, Photos, Nothing | |
| Picture size | 1080p, 480p, 720p, Largest | 480p is 4:3. If the phone does not support a size, the next smaller one is used |
| Frames per second | 30, 15, 24, 60, Custom 1 to 60 | If the camera cannot run at exactly this rate, it runs faster and frames are dropped evenly where possible. The measured rate is `video.measured_fps` |
| Picture quality | Normal, Low, High | Low halves and High doubles the video bitrate; also sets the JPEG quality of photos |
| Photo every | 5 s, 0.5 to 60 s, Marker, Custom 0.2 to 3600 s | Only when recording photos. A photo that is due while the previous one is still being saved is skipped and counted (`photos.skipped`) |
| Zoom | 1x, 0.5x, 2x, 3x, 5x | Limited to what the camera supports |
| Torch, Exposure, Focus | Off, 0 EV, Continuous | Exposure from -2 to +2 EV. Focus *Infinity* only if the camera supports it |
| Stabilization | Off, On | Stabilization hides motion that the sensors still measure |

### Location

| Setting | Values | Notes |
|---|---|---|
| GPS | On, Off | |
| Update interval | 1 s, 2 s, 5 s, 10 s, 30 s | |
| Network and fused location too | Off, On | Written to `location_other.csv` |
| Privacy | Exact, About 100 m, About 10 km, No coordinates | Rounds or removes latitude and longitude. Altitude, speed, WiFi names and the video are not affected |

### Sound

| Setting | Values | Notes |
|---|---|---|
| Microphone | Off, Loudness only, Compressed, Compressed (M4A), 16 kHz WAV, 48 kHz WAV | Per hour: 14 MB compressed, 115 MB or 346 MB as WAV. Recording people without consent is illegal in many countries |

### Other data

| Setting | Values | Notes |
|---|---|---|
| WiFi networks nearby | Off, On | One scan every 30 s. The live card shows the number of networks and the strongest signal |
| Bluetooth devices nearby | Off, On | Bluetooth LE. Android pauses scanning while the screen is off. The live card shows the devices heard in the last 10 s and the strongest signal |
| Weakest Bluetooth signal | All, -90 to -60 dBm | |
| Battery, brightness, network | Off, On | Every 10 s, including WiFi and Bluetooth state |
| Step and heart sensors | Off, On | Makes these sensors selectable. Heart sensors are not available on Android 16 and newer |

### Recording

| Setting | Values | Notes |
|---|---|---|
| Name of new recordings | empty | `{date}`, `{time}` and `{phone}` are replaced |
| Countdown before start | Off, 3 to 30 s | Press again or leave the app to cancel |
| Stop by itself after | Off, 1 to 120 min | Pauses count |
| New recording every | Off, 1 to 60 min | Splits a long recording into parts, with a gap of a few seconds |
| Ask before stopping | Off, On | |
| Keep screen on while recording | Off, On, On (dimmed) | |
| Screen off in the pocket | Off, On | Uses the proximity sensor |
| Beep | Off, Start and stop, Every 10 s too, Every 60 s too | |
| Remote control | Off, On | See [Remote control](#remote-control) |

### Markers

| Setting | Values | Notes |
|---|---|---|
| Label of the volume key | `pothole` | Any text |
| Labels to choose from | `pothole, speed bump, manhole, rough road` | Shown by the Marker button. Comma-separated |
| Vibrate | On, Off | |

### File formats

| Setting | Values | Notes |
|---|---|---|
| Video | MP4 (H.264), MP4 (H.265), MP4 (AV1), MP4 (VP9), MKV (H.264), MKV (H.265), WebM (VP9), WebM (VP8) | MP4 (H.264) plays everywhere; MKV is the most robust against crashes. Falls back to MP4 (H.264) if the phone cannot encode the chosen format |
| Photos | JPEG, PNG (lossless), WebP, HEIC | JPEG comes directly from the camera; the others are converted on the phone. WebP is about half the size of JPEG, PNG about five times larger and slow (use 2 s or more). HEIC requires an H.265 encoder and falls back to JPEG without one |
| Sensors, GPS, markers ... | CSV, TSV, JSON Lines, Excel | Excel records CSV and creates `session.xlsx` when the recording stops |
| Session and notes | JSON, CSV | |
| Also write session.sqlite | Off, On | One table per sensor, written during recording. Doubles the storage needed; the text files remain the primary copy |

Details for each format are in [Data format](data-format.md#other-file-formats).

### Other groups

| Group | Content |
|---|---|
| Export | Combined CSV: time step (5 to 1000 ms, default 100 ms), how several values in one step are combined, and what fills empty cells. Readable time column: Off, UTC or local time |
| Appearance | Dark, Light, Like the phone |
| Sensor rates | One rate per selected sensor: Fastest, or 200 to 1 Hz. Never more than the sensor supports |
| Rules | Edited on the Streams page; see [Rules](#rules) |

## Sensor rates

Android often delivers samples faster than requested, so SLGR drops samples that arrive too early.
It does not low-pass filter them, so fast vibrations can appear as false slow ones (aliasing). For
analysis, record at *Fastest* and resample on the computer.

## Rules

Rules trigger actions automatically. Each rule has one condition and one or more actions.

| Condition | Checked |
|---|---|
| Recording time, speed, acceleration, loudness, battery level or distance from the start passes a value | Once per second |
| A sensor value passes a limit, e.g. `accel.z > 2.5g` (including Bluetooth sensors) | On every sample |
| An MQTT message arrives on a topic, e.g. `home/+` with the text `open` | Immediately; requires an MQTT broker |

**Actions:** set a marker, pause, resume, stop, beep and vibrate, publish to MQTT, send to Meshtastic.

A rule fires when its condition *becomes* true; a condition that is already true at the start waits
until it has been false once. *Not again within* suppresses repeats for a number of seconds. Rules
keep checking during a pause (nothing is recorded meanwhile), so a rule can also *resume*.

Acceleration is the peak value of the last second (9.8 at rest); loudness is the loudest 0.1 s of it.
Distance and speed require a GPS fix. Time and distance cover the whole session, also when it is split
into several recordings. Rules run entirely on the phone and need no network.

## Remote control

With *Remote control* on, other apps (Tasker, NFC tags, home screen shortcuts, web links) can control
SLGR by opening one of these links:

| Link | Action |
|---|---|
| `slgr://start` | Start a recording |
| `slgr://stop` | Stop |
| `slgr://pause`, `slgr://resume` | Pause, resume |
| `slgr://mark?label=text` | Set a marker with a label |

SLGR comes to the front when a link is opened. While this setting is on, any app or web page can use
these links.

## Profiles

A profile holds all settings, sensors, rules and streams of a setup as one JSON text, shared as a file
or QR code. It contains only what differs from the defaults:

```json
{"slgr_profile": 1, "name": "Vibration test", "settings": {"gps_interval": "1 s"}, "sensors": {"accel": "100 Hz"},
 "rules": [{"if": "accel.z >", "value": 24.517, "then": "set a marker"}]}
```

Before a profile is applied, SLGR shows everything it changes, including every address it would send
data to. While a profile is active, the settings are locked; leaving it restores your own settings.
Passwords, headers and keys are only included if you choose so when sharing, and your own credentials
are never sent to a server defined in someone else's profile.

## Time server (NTP)

*Measure now* asks the time server you entered how far the phone's clock is off. This happens only when
you tap it. The result is kept until the next reboot, stored in `session.json` (`ntp`), and used for
the `time` column of exports and streams. `t_ns` is never changed.
