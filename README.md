# BlindSight — Voice-First Navigation Companion

**An accessible, voice-first navigation companion and mobility system for blind and low-vision users.**

BlindSight is worn like ordinary glasses rather than carried like a cane. An ESP32 on the frame reads three distance sensors about thirty times a second and speaks warnings through a speaker on the glasses (&lt;25 cm stop protection) with no network involved; a Raspberry Pi runs YOLOv8-nano to describe a scene at roughly 1.5 seconds per frame; and an accessible Android companion adds tap-to-speak voice control, camera questions, persistent personal memory and four spoken languages (English, Hindi, Punjabi, Bengali).

Licensed MIT — see [LICENSE](LICENSE).

---

## Architecture Overview (v1.5)

BlindSight partitions system responsibilities across three independent tiers so that critical obstacle avoidance never depends on network connectivity:

```
┌────────────────────────────────────────────────────────┐
│  Tier 0 • Ultrasonic Reflex (Hardware Autonomy)         │
│  ESP32 DevKit V1 + 3x HC-SR04 Sonar + PCM5102 I2S DAC   │
│  < 25 cm Stop • 25–45 cm Steer • Zero Network Required │
└──────────────────────────┬─────────────────────────────┘
                           │ ESP-NOW (220-byte chunks)
                           ▼
┌────────────────────────────────────────────────────────┐
│  Hardware Camera (Glasses Mounted)                     │
│  ESP32-CAM (AI Thinker) • Captures QVGA JPEG           │
└──────────────────────────┬─────────────────────────────┘
                           │ Wi-Fi HTTP POST (/analyse)
                           ▼
┌────────────────────────────────────────────────────────┐
│  Tier 1 • Edge Intelligence Gateway                     │
│  Python Flask Server (:5000) • Local YOLOv8n ONNX       │
│  Stores `runtime/latest.jpg` • Serves `/api/latest-frame│
└──────────────────────────┬─────────────────────────────┘
                           │ Wi-Fi / Hotspot HTTP GET
                           ▼
┌────────────────────────────────────────────────────────┐
│  Tier 2 • Native Android Companion App (v1.5)          │
│  260dp Voice Orb • Tap to Speak • Memory Bank          │
│  Fetches Glasses Cam Frame • Multimodal Vision AI      │
└────────────────────────────────────────────────────────┘
```

---

## Key Capabilities

### 1. Voice-First Interaction & Accessible UI
- **Tap-to-speak:** the Android app and web companion open the microphone only after a tap on the orb. There is no automatic "Hey BlindSight" wake-word detection.
- **Giant Touch Target:** a 260 dp orb that is also the push-to-talk button, with distinct haptic feedback (215 px in the web app).
- **Multimodal Scene Vision:** Say *"describe"*, *"what is around me"*, or *"look for me"* to capture the glasses' camera frame and hear what is in front of you. Edge vision takes about 1.5 s per frame on the Pi; when no frame or no model is available the app says so instead of inventing a description.
- **Sighted Helper Live View:** The Android Camera tab displays the live snapshot streamed from the glasses' camera.

### 2. Persistent Offline Memory Bank
- **Teach Facts:** *"remember that my keys are on the desk"* / *"remember the door is on the right"*.
- **Recall Facts:** *"where are my keys?"* / *"what do you remember?"*.
- **Forget Facts:** *"forget keys"* or *"forget everything"*.
- All memories persist securely on-device in `SharedPreferences` and remain accessible offline.

### 3. Multi-Language Support
Supports **4** spoken languages: English (`en`), Hindi (`hi`), Punjabi (`pa`) and Bengali (`bn`) - the four in `SupportedLanguage` (Android) and `LOCKED_LANGUAGES` (web). Switch anytime by saying *"language hindi"* or via the Settings menu. This list used to claim seven, including Tamil, Telugu, Spanish and French, none of which the app ships.

### 4. Tier 0 Hardware Reflex Audio
Generated on the ESP32 itself, so it survives a total loss of network, cloud and phone battery. Thresholds are played at 22,050 Hz through the PCM5102 I2S stereo DAC:
- **Distance &lt; 25 cm:** Critical Stop (`stop.wav`)
- **Distance 25–45 cm:** Steer Left / Steer Right (`left.wav`, `right.wav`)
- **Distance &lt; 100 cm:** Caution Guidance (`careful.wav`)
- **Distance &ge; 100 cm:** Path Clear Confirmation (`clear.wav`)

---

## Glasses Variant (the current build)

The wiring matrix below is the earlier cane-era board (`firmware/esp32_main`), which is what the reflex tier was demonstrated on. The glasses variant lives in `firmware/esp32_glasses` and differs in three ways:

| | Cane-era board | Glasses |
|---|---|---|
| Distance sensors | 3x HC-SR04 ultrasonic (40 kHz echo) | 3x VL53L0X laser time-of-flight (infrared) |
| Link to the phone | none - it speaks for itself | BLE (ESP32's own radio, no extra parts) for reflex data and one-time Wi-Fi provisioning |
| Who speaks | speaker on the board | speaker on the glasses, and the phone into the user's earbuds |

The distance bands are identical on both (stop under 25 cm, steer 25-45 cm, caution under 100 cm, clear above), and both speak a warning rather than staying quiet when a sensor is dead or unverified. `docs/hardware/GLASSES_SOFTWARE_MAP.md` is the authoritative who-talks-to-whom document, and `docs/hardware/` holds the build guides.

---

## Microphone and Privacy

Stated plainly, because a mobility aid should not be vague about a microphone:

- The app opens the microphone only after you tap the center orb, and a recognizer result never starts another session. There is no automatic "Hey BlindSight" or other wake-word listener.
- Recognition runs through Android's `SpeechRecognizer`, built with `EXTRA_PREFER_OFFLINE = false`, so the tapped utterance is **streamed to the device's speech recognition service** rather than kept on the phone.
- Listening stops while BlindSight is speaking or processing, and starts again only after another tap.
- There is **no background recording**: the app declares no `FOREGROUND_SERVICE*` permission and never calls `startForeground()`, so Android withdraws microphone access the moment the app leaves the screen. The two services in the manifest are Android `VoiceInteraction` components, which the system binds only if the user picks BlindSight as their device assistant.
- The glasses themselves have no microphone. The distance-sensor reflex needs no audio input at all.

---

## Hardware Specifications & Wiring Matrix

Configured in `firmware/esp32_main/BlindSight_Main_ESP32.ino`:

| Component | Function | ESP32 GPIO | Notes |
|---|---|---|---|
| **Left Sonar** (HC-SR04) | Trigger / Echo | `TRIG 13` / `ECHO 34` | 1kΩ / 2kΩ voltage divider on Echo line (GPIO 34 input-only) |
| **Center Sonar** (HC-SR04) | Trigger / Echo | `TRIG 14` / `ECHO 35` | 1kΩ / 2kΩ voltage divider on Echo line (GPIO 35 input-only) |
| **Right Sonar** (HC-SR04) | Trigger / Echo | `TRIG 27` / `ECHO 39` | 1kΩ / 2kΩ voltage divider on Echo line (GPIO 39 input-only) |
| **PCM5102 I2S DAC** | BCK (Bit Clock) | `GPIO 26` | Direct 16-bit 44.1kHz / 22.05kHz PCM audio |
| **PCM5102 I2S DAC** | WS / LRCK (Word Select) | `GPIO 25` | Left / Right audio framing |
| **PCM5102 I2S DAC** | DIN (Data In) | `GPIO 22` | Reflex audio playback to earphones |
| **Tactile Push Button** | Push-To-Talk / Setup | `GPIO 32` | Active LOW; short press fires reflex, hold &ge;3s opens setup portal |
| **Status LED** | System Beacon | `GPIO 2` | Onboard status indicator |

### Glasses variant (3× VL53L0X laser ToF)

The matrix above is the **cane** build. The glasses build uses the same DevKit V1,
the same audio and button pins, and laser time-of-flight ranging instead of
ultrasonic — a different sensor, a different bus, and one extra problem the cane
never had: three VL53L0X chips all power up at I²C address `0x29`, so the firmware
holds each one's XSHUT line low and re-addresses them one at a time to `0x30`,
`0x31` and `0x32`. The breakout boards have onboard pull-ups on **XSHUT and
GPIO1**, not on SDA/SCL. XSHUT is driven by the ESP32, so do not add the old
10 kΩ XSHUT pulldowns: while the ESP32 pin is high-impedance during reset they
form a divider with the onboard pull-up and can leave XSHUT at an undefined
level. GPIO1 is unused.

The XSHUT/GPIO1 pull-ups do **not** bias the I²C bus. SDA and SCL need their own
pull-ups to 3V3; check whether the breakouts, wiring or another bus device
provides them before adding a pair near the ESP32.

Configured in `firmware/esp32_glasses/BlindSight_Glasses.ino`:

| Component | Function | ESP32 GPIO | Notes |
|---|---|---|---|
| **All 3 VL53L0X** | I²C SDA / SCL | `SDA 21` / `SCL 23` | one shared bus; 100 kHz boot/addressing, 400 kHz ranging with automatic 100 kHz fallback; verify separate SDA/SCL pull-ups to 3V3 |
| **VL53L0X LEFT** | XSHUT → address `0x30` | `GPIO 13` | module pulls XSHUT up; do not add a pulldown |
| **VL53L0X CENTRE** | XSHUT → address `0x31` | `GPIO 14` | module pulls XSHUT up; do not add a pulldown |
| **VL53L0X RIGHT** | XSHUT → address `0x32` | `GPIO 27` | module pulls XSHUT up; do not add a pulldown |
| **PCM5102 I2S DAC** | BCK / WS / DIN | `GPIO 26` / `25` / `22` | as the cane build |
| **Tactile Push Button** | reflex reading / portal | `GPIO 32` | active LOW; hold ≥3 s opens the setup portal |
| **ESP32-CAM + OV2640** | image source | — | ESP-NOW to this board, not wired to it |

Full wiring, power tree, flashing order and pre-power checklist:
[`docs/hardware/BlindSight_Glasses_Circuit_v3.html`](docs/hardware/BlindSight_Glasses_Circuit_v3.html).
Pin data in table form: [`docs/hardware/GLASSES_V1_PIN_CHART.md`](docs/hardware/GLASSES_V1_PIN_CHART.md).
The same data as a printable spreadsheet with a build checklist:
[`docs/hardware/Blindsight_Pin_Connection_Chart.xlsx`](docs/hardware/Blindsight_Pin_Connection_Chart.xlsx).
It is generated from the firmware by `tools/make_pin_chart_xlsx.py`, so do not
edit it by hand — run the generator instead.

**Neither build has been assembled.** Both firmware sketches compile in CI for
their boards; the reflex tier that was demonstrated ran on the cane's HC-SR04
board. Distances, currents and ranges in these documents are datasheet or design
figures, not measurements.

---

## Connecting the Android App to the Hardware Cam

1. **Start the Edge Gateway:**
   ```bash
   python edge_server/server.py
   ```
   Note the local IP address printed in the terminal (e.g. `http://192.168.1.100:5000` or `http://192.168.29.173:5000`).

2. **Connect the ESP32 Glasses:**
   - Power on the Main ESP32. On first boot (or by holding the button for 3 seconds), join the Wi-Fi AP **`BlindSight-Setup`**.
   - Navigate to `http://192.168.4.1` on your phone browser.
   - Enter your venue Wi-Fi credentials and the **Edge Server IP** (e.g. `192.168.1.100`) and port (`5000`). Tap Save.
   - The glasses will now stream camera frames to `http://<server_ip>:5000/analyse` and play audio alerts via I2S.

3. **Configure the Android App:**
   - Open the **BlindSight** app on your Android phone.
   - Tap the **Settings** icon (top right) and enter your **Glasses Gateway URL** (e.g. `http://192.168.1.100:5000`).
   - Switch to the **Camera Vision** tab: the live snapshot from the glasses camera will display automatically.
   - Say *"describe"* or tap the mic button to hear immediate multimodal scene descriptions.

---

## Sideloading the Android APK

1. **Direct Download:** Download [`BlindSight.apk`](https://blindsightai.vercel.app/BlindSight.apk) onto your Android phone (`minSdk 26` = Android 8.0 Oreo, `targetSdk 36` = Android 16). That URL always serves the newest CI build; `/version.json` beside it reports the exact version, build number and size, and is what the app polls to announce updates.
   CI keeps one Android signing key in the encrypted GitHub Actions cache so
   updates can install in place. Builds published before that change each used a
   different key; moving from one of those old builds requires one uninstall and
   reinstall. Later updates keep the same certificate.
2. **Allow Installation:** When prompted by Android security, allow installation from Unknown Sources for your browser or file manager.
3. **Launch & Speak:** Grant Microphone and Camera permissions, then tap the center button to speak. The app does not listen for a wake phrase.

---

## Development & Build Commands

### Android Companion App
```bash
./gradlew assembleDebug      # Compiles app/build/outputs/apk/debug/app-debug.apk
```

### Edge Intelligence Gateway
```bash
pip install -r edge_server/requirements.txt
python edge_server/server.py      # bench test: Flask's own server on 0.0.0.0:5000

# as a service (what blindsight-voice.service runs):
gunicorn --workers 1 --threads 8 --timeout 120 wsgi:app   # from inside edge_server/
```

`--workers 1` is a requirement, not a tuning choice. The gateway keeps the last
vision description, the frame timestamp, `MIC_LOCK`, `ASSISTANT_LOCK` and the
hourly sweeper thread in process memory, so extra workers each get their own copy
and the locks stop locking. Threads share it. `edge_server/wsgi.py` and
`python server.py` share the same startup policy: no continuous wake-word
listener. Microphone capture happens only when a client explicitly calls
`/api/listen` or `/api/transcribe`.

Provider keys belong only on server boundaries. There are two:

* the Raspberry Pi gateway, using an untracked `.env` beside `edge_server/server.py`;
* the public web app's same-origin `api/ai.py` Vercel function, using the
  project's server environment variables. The browser posts to `/api/ai`; it
  never receives the key. Add `GEMINI_API_KEY` and/or `GROQ_API_KEY` under
  **Vercel → Project → Settings → Environment Variables**, then redeploy.
  Do not add a `VITE_`-prefixed provider key: Vite inlines those into the public
  JavaScript bundle.

The gateway's own `.env` looks like this:

```bash
GROQ_API_KEY=gsk_your_own_key   # /api/llm, camera vision and /api/transcribe
GEMINI_API_KEY=your_own_key     # optional vision fallback on /api/llm and /api/chat
```

**The gateway is open by default and serves plain HTTP.** Anything that can reach
the Pi can call every route and spend that key. Two protections exist and stay off
until you set them, so enabling them is a choice rather than a surprise:

```bash
BLINDSIGHT_API_TOKEN=a_long_random_string   # bearer token on the 10 sensitive routes
BLINDSIGHT_CHAT_RATE_LIMIT=20               # POSTs per minute per address, then 429
```

`/health` stays open either way and reports `auth_required` and
`rate_limit_per_minute`, so a client can tell "offline" from "wrong token".

Both clients can now be given the token, so the gateway can actually be closed:

* **Android:** Settings → BlindSight Hardware → **Gateway token**. The field is
  masked, "Show token" reveals it for verification, and leaving it blank keeps a
  token that is already saved. Only whether a token exists is kept in the UI
  state — the secret itself stays in the repository's private preferences.
* **Web:** the edge camera modal, beside the gateway address.

Generate the value rather than inventing one:
`python3 -c "import secrets; print(secrets.token_urlsafe(24))"`. The gateway warns
at startup below 16 characters and never prints the token itself.

A token is not encryption: without TLS it still crosses the LAN in clear text. Use
it on a network you control. If a client has no token, the protected routes answer
401 and the app falls back to its offline answers, which say they are offline,
rather than presenting a gateway failure as a network one.

Both variables were documented here for a long time and read by nothing at all,
which is worse than absent: copying the template implied protection that did not
exist. `tools/test_edge_server.py` now fails if a documented variable is unread,
and fails if either is listed while unenforced or enforced while undocumented.

The phone carries no key in a published build. When it has none in its settings
it asks the configured gateway on `/api/llm`, so the APK contains no credential
to extract. Camera vision then falls back to the hosted `/api/ai` function, which
uses the same server-side Vercel provider keys as the web app and answers only
after a vision provider has received the frame. Chat uses the gateway and then
its offline answers. The microphone opens only after a tap; there is no
continuous wake-word listener. `/health` reports
`groq_proxy_active` so a caller can see whether the gateway can answer for it.
The web companion uses
`/api/ai` first and the Pi gateway second; a Vercel deployment with no provider
key returns `503 no_server_key`, and the browser still tries the configured Pi.
`tools/check_secrets.py` runs in CI and fails the build on a committed key,
including one hidden by `.reversed()`, base64 or hex - two real keys were once
shipped that way.

### Autonomous Verification & Benchmark Suite
```bash
python run_continuous_debug_and_train.py  # Synthetic-frame vision timing + gateway endpoint checks
                                          # Read the warnings in the report it writes before quoting it
```

### Production Web Portal
```bash
npm install
npm run build                # Compiles production distribution to dist/
```

---

## Authors & License

- **Authors:** Aagastaya Verma and Lavyansh Verma (Class 9), mentored by Rumpa Dutt, DAV Public School, East of Loni Road
- **License:** Open Source under the [MIT License](LICENSE).
