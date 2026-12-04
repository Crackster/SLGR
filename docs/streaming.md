# Streaming and connected devices

[HTTP](#http-server) ·
[MQTT](#mqtt-broker) ·
[Bluetooth sensors](#bluetooth-sensors) ·
[Meshtastic](#meshtastic) ·
[Other phones](#other-phones)

All of these features are configured on the **Streams & rules** page and are off by default.

SLGR has no server of its own. Data is only sent to addresses you enter, only during a recording
(also with the screen off), and the recording on the phone is complete without it. Location privacy
settings apply to streams as well. Addresses and passwords are not stored in `session.json` or exports.

Plain `http://` and `tcp://` connections are not encrypted. Use them only on networks you trust, and
`https://` or `ssl://` everywhere else.

## HTTP server

SLGR sends a POST request with a JSON body. The format is compatible with the one used by the
*Sensor Logger* app, so existing receivers for it work:

```json
{"messageId": 1, "sessionId": "session_20260102_153000", "deviceId": "16e84728",
 "payload": [{"name": "totalacceleration", "time": 1769000000000000000, "values": {"x": 0.1, "y": 0.2, "z": 9.8}}]}
```

- `time` is UTC in nanoseconds.
- A message is sent every 0.2 to 30 s, or after 100 or 1000 samples.
- Any response from 200 to 299 counts as delivered.
- Messages that could not be delivered are queued in a file (up to 100 MB; the oldest are dropped
  first) and sent in order when the server is reachable again, also during later recordings, but
  only to the address they were created for.
- Redirects are not followed. `.local` host names are supported.
- Optional headers (for example `Authorization`) and a list of sensors to send can be set.

Sensor names in streams:

| In SLGR | In streams |
|---|---|
| accel, linear_accel | totalacceleration, accelerometer |
| gyro, magnetic_field | gyroscope, magnetometer |
| attitude | orientation (yaw, pitch, roll in rad; qx, qy, qz, qw) |
| pressure, relative_altitude | barometer |
| step_counter | pedometer |
| others | the SLGR name |

A minimal receiver for testing:

```python
import http.server

class Receiver(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        print(self.rfile.read(int(self.headers["Content-Length"]))[:200])
        self.send_response(200)
        self.end_headers()

http.server.HTTPServer(("", 8000), Receiver).serve_forever()
```

## MQTT broker

- Protocols: `tcp://`, `ssl://`, `ws://` or `wss://`, with optional user name and password.
- Topic: `slgr/{device_id}/{sensor}` by default. `+` and `#` are only for listening, so in the topic
  they are replaced by `_`.
- Messages use the same JSON as above, sent for every sample or every 0.2 to 30 s.
- While the broker is unreachable, up to 50,000 samples are buffered in memory; some can be lost.
- Private certificate authorities work once installed in Android's settings.

With **Obey commands** on, SLGR listens on `slgr/{device_id}/command` for `mark`, `mark <label>`,
`pause`, `resume` and `stop`. A recording cannot be started this way, because Android does not allow
background apps to open the camera.

## Bluetooth sensors

| Type | Supported |
|---|---|
| Broadcasting, no pairing | RuuviTag (formats 3 and 5), Xiaomi / Mijia (MiBeacon, pvvx, atc1441), BTHome v2, including encrypted devices with their bind key |
| Connected | Heart rate (0x180D), cycling speed and cadence (0x1816), cycling power (0x1818) |
| Custom | Your own decoder in JSON or JavaScript |

Values are written to `ble.csv` and appear in the live cards, streams and rules.

A custom decoder reads the bytes of a device's advertisement. In JSON:

```json
{"service": "181a", "values": [{"name": "temperature", "offset": 6, "type": "int16be", "scale": 0.1, "unit": "°C"}]}
```

Or in JavaScript:

```javascript
function decode(data) { return {temperature: data.service["181a"][7] / 10}; }
```

`manufacturer` works like `service`. Types: `int8`, `uint8`, and signed or unsigned 16, 24 and 32 bit
integers and `float32`, each with `le` or `be`. Scripts can only read these bytes, have no network or
file access, and are stopped if they run too long.

## Meshtastic

Pair the radio in Android's Bluetooth settings first. SLGR then sends the position and a short summary
every 30 to 600 s, and optionally markers and notes. Anyone with the channel key can read these messages.

## Other phones

Phones on the same WiFi network with the same shared code show each other's live values side by side.
They find each other automatically, or you enter their addresses. The code itself is never sent, but
the values are not encrypted. This works only while SLGR is open or recording.
