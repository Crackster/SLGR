# Data format

[Timing](#timing) ·
[Files](#files) ·
[Other file formats](#other-file-formats) ·
[session.json](#sessionjson)

Each recording is a folder `session_YYYYMMDD_HHMMSS` (local time). If two recordings start in the
same second (for example when a recording is split), the second one ends in `_2`.

## Timing

`t_ns` uses the same clock in every file: nanoseconds since the phone booted, including deep sleep
(`SystemClock.elapsedRealtimeNanos()`). Sensor and camera timestamps are converted to this clock on
the phone; `clock_base` in `session.json` records how.

To convert to UTC:

```
utc_ns = t_ns + elapsed_to_utc_offset_ns     (from session.json)
```

The offset is based on the phone's clock. For higher accuracy, use the `t_ns` / `utc_ms` pairs in
`gps.csv`, or the `ntp` offset if a time server was measured.

## Files

The names below are those of the default formats. Other formats keep the same columns and fields;
see [Other file formats](#other-file-formats).

### video.mp4

H.264 without sound (sound is a separate file), 1920x1080 at 30 fps by default. The picture is stored
in sensor orientation with a rotation flag set at START. Pauses are cut out. Only when recording video.

### frames.csv

| Column | Meaning |
|---|---|
| frame_index | 0, 1, 2 ... Row N is exactly the Nth frame of the video |
| t_ns | Capture time of the frame (start of exposure) |

Match frames by `frame_index`, not by the timestamps inside the video file, which start at 0.

### photos/ and photos.csv

Only when recording photos. Each file is named after its capture time `t_ns`, with the extension of
the photo format (`.jpg`, `.png`, `.webp`, `.heic`).

| Column | Meaning |
|---|---|
| t_ns | Capture time (start of exposure) |
| file | Path inside the session folder |
| rotation_degrees | Rotate clockwise by this to display upright. JPEG files also carry it in EXIF; PNG, WebP and HEIC are stored upright (0) |

### imu.csv

| Column | Meaning |
|---|---|
| t_ns | Time of the sample |
| sensor_type | `accel` (including gravity), `linear_accel` (without gravity), `gyro`, `gravity`, `magnetic_field`, `orientation` |
| x, y, z | Phone axes: x right, y up, z out of the screen. m/s² for accel, linear_accel and gravity; rad/s for gyro; µT for magnetic_field; degrees (azimuth, pitch, roll) for orientation |

Contains the selected three-axis sensors, interleaved: filter by `sensor_type` first. Rows of
different sensors may be slightly out of time order.

### other_sensors.csv

All other selected sensors, plus two values calculated by SLGR: `attitude` (from the rotation vector)
and `relative_altitude` (from air pressure, in metres, 0 at START). Only present if at least one such
sensor is selected.

| Column | Meaning |
|---|---|
| t_ns | Time of the sample |
| sensor_type | Android's name, e.g. `pressure`, `light`, `rotation_vector`. Names like `type_65568` are manufacturer-specific sensors; `session.json` lists their real names |
| values | One or more numbers separated by `;`, as in Android's `SensorEvent.values`. Single values: pressure (hPa), light (lux), proximity (cm), relative_humidity (%), ambient_temperature (°C). `attitude`: qx, qy, qz, qw, then yaw, pitch, roll and tilt-compensated heading in degrees |

On-change sensors write a row only when their value changes. Their first row is the last known value
and can be older than the start of the recording.

### gps.csv

Header only until the first fix. Values the receiver does not report are left empty. Fixes with 0
satellites and no speed accuracy are discarded: these are estimates by the phone (common indoors) with false zero speed and
altitude.

| Column | Meaning |
|---|---|
| t_ns | Time of the fix |
| utc_ms | UTC time from the GPS receiver, in ms since 1970 |
| lat, lon | Degrees, WGS84 |
| alt | Altitude above the WGS84 ellipsoid, m |
| speed_mps | Speed, m/s |
| bearing | Direction of travel in degrees, 0 = north, 90 = east |
| acc_m | Horizontal accuracy, m (68 % confidence) |

### location_other.csv

The same columns as `gps.csv`, plus `provider`: `network` (WiFi and cell towers) or `fused` (Android's
combined location, Android 12 and newer). Only if enabled.

### audio.wav or audio.aac, loudness.csv

Mono, 16 bit. Pauses are cut out. A WAV header can count only 4 GiB (about 12 hours at 48 kHz): beyond
that both sizes are `0xFFFFFFFF` ("size unknown") and the samples continue to the end of the file.
FFmpeg reads such a file to its end; some other tools stop at 4 GiB. *New recording every* in the
settings avoids the limit.

| Column | Meaning |
|---|---|
| t_ns | Capture time of the first sample of each 0.1 s block |
| first_sample | Index of that sample in the WAV file. In AAC files it is later by the encoder delay (a few hundredths of a second) |
| dbfs | Loudness: 0 = full scale, -120 = silence. Not calibrated |

### events.csv

| Column | Meaning |
|---|---|
| t_ns | When the key press or tap was handled, so after the actual event by your reaction time |
| type | The marker label. Also `pause` and `resume` (STOP ends a pause), and `rule: ...` for rule actions |

Labels containing commas or quotes are quoted as usual in CSV.

The vibration after each marker shakes the accelerometer for about 0.2 s. If you use markers to label
sensor data, exclude roughly `t_ns` to `t_ns + 0.3 s` around each marker so the vibration is not
mistaken for a real signal.

### wifi.csv, bluetooth.csv, device.csv

| File | Columns |
|---|---|
| wifi.csv | t_ns (when the network was last seen, never before START), bssid, ssid, rssi_dbm, frequency_mhz |
| bluetooth.csv | t_ns, address (many devices change it every few minutes), name, rssi_dbm, data_hex (raw advertisement) |
| device.csv | t_ns, name, value. Names: battery_percent, battery_voltage_mv, battery_temperature_c, battery_charging, battery_plugged, screen_brightness, network, wifi_connected, wifi_rssi_dbm, bluetooth_on, bluetooth_connected |

### ble.csv

Only if *Record Bluetooth sensors* is on.

| Column | Meaning |
|---|---|
| t_ns | When the phone received the value |
| device | The name you gave the sensor |
| quantity, value, unit | e.g. `temperature`, `21.5`, `°C` |
| rssi_dbm | Signal strength, if known |

### session.sqlite

Only if *Also write session.sqlite* is on: one table per sensor, with the same columns as the SQLite export.

### notes.json

Name, tags and note, if any were entered. Same format as the session file.

## Other file formats

Formats are chosen in **Settings > File formats**.

| Format | Difference from the default |
|---|---|
| TSV (`imu.tsv` ...) | Tab-separated, no quotes |
| JSON Lines (`imu.jsonl` ...) | One JSON object per row; `null` for empty values. About twice the size of CSV |
| CSV for session and notes (`session.csv`, `notes.csv`) | Columns `key` and `value`; nested fields joined with dots, e.g. `sensors.accel.samples,14337` |
| Excel (`imu.csv` ... and `session.xlsx`) | Records CSV, then creates `session.xlsx` at STOP: one sheet per table, numbers as numbers, with the time columns of the exports. Tables over 1,000,000 rows continue on further sheets (`imu_2` ...). If the workbook cannot be created, the recording is not affected |
| MKV (`video.mkv`) | Matroska, playable in VLC, mpv, FFmpeg, OBS and Android. Written in one-second clusters, so after a crash everything except the last second is playable (an MP4 needs its index at the end). Rotation is stored as Matroska projection roll, which FFmpeg-based players apply |
| WebM (`video.webm`) | No rotation flag: rotate by `video.rotation_degrees` |
| H.265, AV1, VP9 | About 40 % smaller than H.264. Phones without a hardware encoder encode in software, which can drop frames: check `measured_fps` first |
| PNG, WebP, HEIC photos | Rotated upright when saved, so `rotation_degrees` is 0 |

Data files are written line by line and saved to storage once per second, so a crash or an empty
battery loses at most about the last second, and the last line may be cut off. An
`.xlsx` file is a zip archive that is only readable once complete, and a sheet holds at most 1,048,576
rows. That is why the Excel option records CSV and creates the workbook at the end. Any recording can
also be exported to Excel later.

Reading the formats with pandas:

```python
imu = pandas.read_csv("imu.csv")                  # CSV
imu = pandas.read_csv("imu.tsv", sep="\t")        # TSV
imu = pandas.read_json("imu.jsonl", lines=True)   # JSON Lines
```

## session.json

Written at START (so the clock mapping survives a crash) and completed at STOP.

| Field | Meaning |
|---|---|
| session | Folder name |
| finished | `false` if the app crashed or was killed; sensor, GPS and video statistics are then missing |
| stop_reason | `user`, `auto_stop`, `split`, `rule`, `mqtt`, `low_storage`, `write_error` or `service_destroyed` |
| app_version, device_manufacturer, device_model, android_version, android_sdk | Recording app and phone |
| start_elapsed_ns, start_utc_ms | Both clocks, read together at START |
| stop_elapsed_ns, stop_utc_ms | Both clocks, read together at STOP |
| elapsed_to_utc_offset_ns | Add to `t_ns` to get UTC in ns |
| paused_ns | Total length of all pauses |
| settings, rules | Settings and rules used for this recording |
| ntp | Only if measured: `server`, `elapsed_to_utc_offset_ns`, `phone_clock_error_ns`, `round_trip_ns` |
| sensors.* | One entry per selected sensor. accel, linear_accel and gyro are always listed; if one is missing, the phone does not have it |
| sensors.*.hardware | Sensor name reported by the phone |
| sensors.*.available | `false` if Android refused to start the sensor |
| sensors.*.enabled | Whether the sensor was selected |
| sensors.*.requested_rate | The chosen rate |
| sensors.*.samples, measured_rate_hz | Number of samples and their average rate, excluding pauses |
| sensors.*.clock_base, clock_offset_ns | Clock used by the hardware and the offset applied (see below) |
| dropped_samples | Samples lost because the phone could not keep up. Should be 0 |
| ble | Number of values per Bluetooth sensor |
| gps_fixes, events | Number of GPS fixes and of markers (without pause and resume) |
| video.file, format | File name and actual format, e.g. `MP4 (H.265)` |
| video.camera | `rear` or `front` |
| video.width, height, rotation_degrees | Stored size; rotate clockwise by `rotation_degrees` to display upright |
| video.frames, measured_fps | Number of frames and average rate |
| video.requested_fps, camera_fps | The chosen rate and the rate the camera ran at |
| video.camera_timestamp_source | What the camera driver reports: `realtime` or `unknown` |
| video.clock_base, photos.clock_base, clock_offset_ns | As for sensors |
| photos.photos, interval_s, skipped | Number of photos, interval (0 = at markers), photos skipped because the camera was busy |
| audio.sample_rate, samples | Sample rate and number of samples |
| audio.time_source | `audio_timestamp` (from the audio hardware) or `arrival` (less precise, a few hundredths of a second late) |

`clock_base` values:

| Value | Meaning |
|---|---|
| `elapsedRealtime` | Already the target clock |
| `monotonic` | A clock that stops during sleep; converted. Normal for video |
| `both_equal` | The phone has not slept since boot, so both clocks are equal |
| `elapsedRealtime_assumed` | On-change sensor: Android's documented clock is assumed |
| `unknown_aligned_to_arrival` | **Problem:** the driver uses an unknown clock. Timestamps are shifted by an unknown constant delay |
| `no_data` | No sample arrived (normal for a sensor that is not selected) |
