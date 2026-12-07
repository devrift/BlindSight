# BlindSight — Repository Error Audit

Date: 2026-10-17 · Branch audited: `arena/b3d8a5c0-blindsight` @ `1246039`
Method: full read of all 42 tracked files, `ruff` static analysis, Python compile checks,
live Flask test-client probes of every endpoint, HTML well-formedness parse, binary
integrity checks, and upstream verification of ESP-IDF / esp32-camera / PlatformIO headers
via the GitHub API.

**35 findings.** Items marked *verified* were reproduced at runtime or confirmed against
upstream sources, not inferred.

---

## A. Blockers — the repo does not build or run

### A1. `.gitignore` contains a committed, unresolved merge conflict
Lines 1, 41, 55 hold `<<<<<<< HEAD`, `=======`, `>>>>>>> 2b0cbbc5…`. `git status` is clean
and there is no `.git/MERGE_HEAD` — **the conflict markers were committed as content.**
Git treats them as literal ignore patterns, so the file is invalid and neither side's rules
apply cleanly.

### A2. `edge_server/vision_ai.py` contains 9 committed merge conflicts → hard `SyntaxError`
Conflict blocks at lines 64/75/81, 158/160/162, 293/295/297, 305/307/309, 324/341/353,
358/371/382, 387/390/392, 427/435/443, 448/456/461.

*Verified* — this is exactly how `server.py` invokes it:
```
$ python3 edge_server/vision_ai.py uploads/image.png
  File "edge_server/vision_ai.py", line 81
    >>>>>>> 2b0cbbc5…:blindsight/pi_server/vision_ai.py
SyntaxError: invalid decimal literal        exit code = 1
```
Consequence: **Tier 1 — the headline "offline edge reflex" — is 100% dead.** Every
`POST /analyse` swallows the `CalledProcessError` and speaks `SAFE_FALLBACK`. The model is
never loaded, no detection ever runs.

### A3. `edge_server/vision_ai.py.orig` is committed
A merge-tool backup artifact, tracked in git. Delete it (and add `*.orig` to `.gitignore`).

### A4. `firmware/esp32_main/src/main.cpp` will not compile with the committed `platformio.ini`
`main.cpp:37` uses the ESP-IDF 5 / Arduino-core-3.x ESP-NOW callback signature with **no
version guard**:
```cpp
void onData(const esp_now_recv_info_t *info, const uint8_t *data, int len)
```
*Verified against upstream:*
- `platform = espressif32` (unpinned) resolves to platform-espressif32 **6.13.0**, whose
  `platform.json` pins `framework-arduinoespressif32 ~3.20017.0` = **arduino-esp32 2.0.17** (IDF 4.4).
- arduino-esp32 2.0.17 `esp_now.h:89`:
  `typedef void (*esp_now_recv_cb_t)(const uint8_t *mac_addr, const uint8_t *data, int data_len);`
  — `esp_now_recv_info_t` **does not exist**.
- ESP-IDF v5.1 `esp_now.h:109` is where the `esp_now_recv_info_t` form appears.

So the PlatformIO build fails on an unknown type. The `.ino` in the *same folder*
(`BlindSight_Main_ESP32.ino:78-86`) already handles this correctly with
`#if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3` — `main.cpp`
simply never got the guard. Either add the guard or pin the core (`platform = pioarduino/…`,
`board_build.arduino.memory_type`), but pinning is required either way for reproducibility.

---

## B. Critical — safety and correctness

### B1. ⚠️ Fail-open vision: the code announces "path clear" when vision never ran
The `HEAD` side of the `vision_ai.py` conflict (lines 427-434, 448-455) makes `main()`
print `"Path ahead appears clear."` and **exit 0** when the image is missing, when no ONNX
model is found, and when inference throws.

This contradicts the same file's own contract, twice:
- module docstring: *"Any failure (no model, unreadable image, backend error) exits
  non-zero with the reason on stderr, so server.py speaks its safe fallback instead of
  announcing a clear path."*
- `run_inference`: *"Returning no detections here would be spoken as 'path clear'"* → raises `RuntimeError`

…and `main()` then catches that `RuntimeError` and prints "Path ahead appears clear." anyway.

For a mobility aid for blind users, **telling the user the path is clear when the model
never loaded is the single worst failure mode in this codebase.** The incoming `2b0cbbc`
side (exit 1 + reason on stderr) is the safe one. This must drive how A2 is resolved —
it is not a cosmetic pick-a-side merge.

### B2. `/health` reports a healthy vision pipeline that is completely broken
`VisionService.configured` is just `bool(self.settings.vision_command)` — true whenever
`shlex.split()` yields a non-empty list. It never checks that the script parses or that a
model file exists. *Verified live*, with `vision_ai.py` a SyntaxError and no `.onnx` present:
```json
{"last_vision_success": null, "status": "ok", "vision_model_configured": true}
```
A health endpoint that cannot detect the total failure of the product's primary function.

### B3. `/api/latest-frame` and `/api/chat?use_camera=true` serve a committed placeholder as if it were live
Both fall back to `uploads/image.png` — a 152×155 PNG that is **tracked in git** (see D7).
*Verified*: `GET /api/latest-frame` → `200 image/png 3464 bytes`, i.e. the placeholder.
So the PWA's "Live Vision Feed" displays a stale committed image as a live camera frame,
and the cloud assistant answers "what's in front of me?" about that placeholder while the
user believes it is describing their real surroundings. No staleness check, no timestamp,
no "no camera data" state.

### B4. `BlindSight_Main_ESP32.ino:194` requests a route that does not exist
```cpp
audio.begin(String(PI_URL) + "/audio");   // -> 404
```
The server only serves `/audio/<request_id>` (16 hex chars). *Verified*: `GET /audio` → **404**.
So the Arduino-IDE flashing path — the one the README tells users to follow — never plays
any AI audio response. `src/main.cpp` does this correctly by parsing `audio_url` out of the
JSON reply (`audioPathFromReply`). `Install_BlindSight_Main_ESP32.ps1:96` repeats the bug.

### B5. No LittleFS assets exist, so the documented offline fallback is silent
`platformio.ini` declares `board_build.filesystem = littlefs`, and `playFile()` is called for
`/analysing.wav`, `/left.wav`, `/right.wav`, `/stop.wav`, `/careful.wav`, `/clear.wav`.
But there is **no `data/` directory and zero `.wav` files** in the repo, and `.gitignore`
blocks `*.wav` so they can never be committed. `playFile()` returns silently on a missing
file. Net effect: README §Core Features 2 — *"instant local LittleFS WAV clips … without
depending on the network"* — produces **total silence**.
`Blindsight_Click_by_Click_Guide.md:112` tells you to `cd /path/to/blindsight/main_esp32/data`:
a directory that does not exist, at a path that no longer exists.

### B6. Both firmwares block forever in `setup()` on Wi-Fi, defeating the offline fallback
```cpp
while (WiFi.status() != WL_CONNECTED) { delay(300); Serial.print('.'); }
```
No timeout, no retry cap. If the hotspot is absent, `loop()` never runs — so the button and
the 3× HC-SR04 ultrasonic fallback never execute. This directly contradicts the README's
central safety claim that the ultrasonic path works "without depending on the network."
Present at `.ino:210`, `main.cpp:80`, cam `.ino:112`, cam `main.cpp:79`, PS1:98.
ESP-NOW does not even require an association — a bounded wait plus `WiFi.setSleep(false)`
and an explicit channel match would fix both the hang and the ESP-NOW pairing fragility.

---

## C. High

### C1. `edge_server/blindsight.service` points at a deleted directory — the unit cannot start
```ini
WorkingDirectory=/home/pi/blindsight/pi_server
ExecStart=/usr/bin/python3 /home/pi/blindsight/pi_server/server.py
```
The real server is `edge_server/server.py`. Also: `After=network-online.target` with no
matching `Wants=network-online.target` (so it does not actually wait for the network), no
`Environment=PYTHONUNBUFFERED=1` (logs buffer instead of streaming), and it would run the
Flask dev server as the production service.

### C2. `blindsight/` is a half-deleted orphan tree, still tracked in git
Contains `pi_server/server.py`, `pi_server/requirements.txt`,
`main_esp32/include/secrets.example.h`, `camera_esp32cam/include/secrets.example.h` — but
`pi_server/vision_ai.py`, `pi_server/models/`, `main_esp32/src/`, `camera_esp32cam/src/`,
`templates/` and `static/` are all gone. `pi_server/server.py` cannot work: its
`load_settings()` looks for a `vision_ai.py` beside itself (absent), and `Flask(__name__)`
with no `templates/` means no `/` route and no PWA. Dead duplicate of `edge_server/server.py`.

### C3. `playWavStream` can infinite-loop and smash the stack on a malformed WAV
`main.cpp:56` and PS1:85:
```cpp
for (int i = 0; i < samples; i += channels) { out[outn++] = v; out[outn++] = v; }
```
If `channels == 0`, `i` never advances while `out` (512 elements, stack) overflows. The
`.ino:121` guards this (`if (channels < 1) channels = 1;`); `main.cpp` and the PS1 do not.
The WAV header comes off the network, so this is remotely reachable.

### C4. `.ino` and PS1 have no HTTP timeout — every real request times out
HTTPClient defaults to 5 s. The server allows up to 25 s for inference (`server.py:103`)
plus 20 s for espeak (`server.py:115`). Any genuine `/analyse` round trip exceeds the client
timeout. `main.cpp` sets `setTimeout(30000)`, which still under-covers the ~45 s worst case.

### C5. `.ino` and PS1 accept ESP-NOW packets from any transmitter
No sender-MAC validation, so any device on the channel can inject frames into `imageBuf`
and have them uploaded to the Pi. `main.cpp:36-38` does this correctly via
`isCamera(info->src_addr)`. Compounding the confusion: `.ino:25` declares `CAMERA_MAC` and
never uses it, with the comment *"You do NOT need the camera MAC here"* — while
`Blindsight_Click_by_Click_Guide.md` §5.9 instructs you to paste the CAM MAC into
`CAMERA_MAC` and re-flash. Direct contradiction between code and docs.

### C6. `.ino` and PS1 have no partial-frame timeout → corrupt JPEGs uploaded as valid
`main.cpp:90` recovers a stalled frame after 3 s of silence (`lastPacketAt`). Without it, a
frame that loses its final chunk leaves `expectedCount` and `received[]` dirty. If the camera
then reboots and reuses `imageId` (it always restarts at 1), `p->imageId != activeId` is
false, so the stale `received[]` flags survive and a **mixed/corrupt JPEG is uploaded and
fed to the vision model as though valid.**

### C7. Arduino IDE cannot open either sketch the way the README says
README §3 Step A/B: *"Open `firmware/esp32_main/BlindSight_Main_ESP32.ino` in Arduino IDE."*
Arduino requires the sketch to live in a folder of the same name. The folders are
`esp32_main` / `esp32_cam`, so the IDE errors out and offers to relocate the file into a
new subfolder — which then breaks the PlatformIO layout. The two toolchains are fighting
over one directory.

### C8. `Install_BlindSight_Main_ESP32.ps1` always reports success
`$ErrorActionPreference = 'Stop'` does **not** catch native-command failures, and the
`& $cliPath compile …` / `upload …` exit codes are never checked. A failed build still
prints `SUCCESS: Main ESP32 firmware uploaded.` Also: `arduino-cli lib install ArduinoJson`
installs a library the sketch never includes, and the script writes the Wi-Fi password in
**plaintext** to `~/Desktop/BlindSight_Main_ESP32/BlindSight_Main_ESP32.ino`.

### C9. Service worker scope is wrong — the PWA is not actually offline-capable
`index.html:299` registers `/static/sw.js`. A service worker's scope defaults to its own
directory, so it controls only `/static/*` and **never the page at `/`**. Its precache list
(`'/'`, `/static/manifest.json`, `/static/icon.svg`) and its `navigate` fallback to
`caches.match('/')` therefore never apply. *Verified*: `GET /sw.js` → 404 (no root copy).
Fix: serve `sw.js` from the site root, or return a `Service-Worker-Allowed: /` header.

### C10. `sw.js` resolves `respondWith` with `undefined`
```js
return cached || fetch(event.request).catch(() => {
  if (event.request.mode === 'navigate') { return caches.match('/'); }
});   // <- non-navigation requests fall through to undefined
```
`respondWith` must resolve to a `Response`; `undefined` is a spec violation that turns every
offline subresource fetch into a hard failure instead of a graceful miss.

### C11. Unbounded disk growth in `runtime/`
`/analyse` writes `{sha256[:16]}.jpg`, `{…}.wav` and `latest.jpg` on every request and never
deletes them (only the corrupt-JPEG path calls `unlink`). *Verified*: one test request left
`runtime/f6f9f5fc999c775b.jpg` and `runtime/latest.jpg` behind, and the 503 path leaks the
`.jpg` too. On a 1 GB Pi 3B+ this fills the SD card. Separately, `/audio/<id>` keeps every
spoken response replayable forever — a privacy issue for a device used by a disabled person
in their own home.

### C12. `/api/chat` is unauthenticated and unrate-limited, holding a paid API key
Bound to `0.0.0.0:5000` via `app.run(...)` (the Flask **dev server**) under systemd. Anyone
on the LAN can burn the OpenRouter budget and pull the latest camera frame of a blind user's
surroundings via `/api/latest-frame`. No token, no allowlist, no rate limit.

---

## D. Medium

### D1. `server.py:60-62` prefers a hardcoded absolute path over the file actually running
```python
prod_vision = Path("/home/pi/BlindSight/edge_server/vision_ai.py")
default_vision = str(prod_vision) if prod_vision.is_file() else local_vision.as_posix()
```
If a stale copy exists at that path, it silently wins over the `vision_ai.py` sitting next to
the running server — so you edit one file and the server executes another.

### D2. README setup step references a file that does not exist
README §1: `cp .env.example .env`. *Verified* — `find . -name ".env*"` returns nothing.
No `.env.example` is committed anywhere, so the documented step fails and
`OPENROUTER_API_KEY` is never set. `/api/chat` then returns `FALLBACK_REPLY` with HTTP
**200**, which `index.html:430` treats as success and **speaks aloud as the assistant's
answer** — the user hears a failure string in the assistant's voice with no indication
anything is wrong.

### D3. `edge_server/requirements.txt` is missing dependencies its own docs need
No `ultralytics`, though the README's model-export one-liner is
`python3 -c "from ultralytics import YOLO; …"`. No `opencv-python`, though `vision_ai.py`
has a `cv2.dnn` fallback branch that can therefore never be taken.

### D4. `edge_server/models/README.md:8` has a stale destination path
`mv yolov8n.onnx blindsight/pi_server/models/` — that directory does not exist. Contradicts
the top-level README, which correctly says `mkdir -p models && mv yolov8n.onnx models/`.

### D5. Two live wiring docs give opposite power/grounding instructions
`WIRING_V2_BUCK_AND_TTL.md` opens with *"**Supersedes the 2-Arduino rail design.** Both
Arduinos are now removed"* and mandates ONE buck rail with ONE common ground.
But `PIN_CONNECTION_CHART.md` and `Blindsight_Click_by_Click_Guide.md` still present the
two-Uno, two-isolated-grounds design as current — including *"**Do not** connect the
separate 5 V rails together."* The top-level README follows v2. Neither v1 doc is marked
superseded, so a builder following `PIN_CONNECTION_CHART.md` wires the device differently
from the README. Safety-relevant.

### D6. `Blindsight_Click_by_Click_Guide.md` §4.2 does not match the code it describes
It tells you to edit `const char *WIFI_SSID = "BlindSight";` etc. "at the top of
`src/main.cpp`". But `main.cpp` has no such literals — it does `#include "secrets.h"` and
`#error`s if that file is absent. Following the guide verbatim leads straight into the
`#error`. The guide also uses the dead `blindsight/main_esp32` / `blindsight/camera_esp32cam`
paths throughout (§3.8, §5.1, §6).

### D7. `uploads/image.png` is tracked in git
Both sides of `.gitignore` specify `uploads/*` + `!uploads/.gitkeep`, but gitignore does not
apply to already-tracked files. A runtime artifact committed as source — and it is the exact
placeholder that leaks into `/api/latest-frame` and `/api/chat` (B3).

### D8. `camera_config_t` field spelling differs between the two camera variants
`BlindSight_Camera.ino:72` uses `pin_sccb_sda` / `pin_sccb_scl` (current spelling).
`src/main.cpp:52` uses `pin_sscb_sda` / `pin_sscb_scl`, which upstream esp32-camera marks
`__attribute__((deprecated("please use pin_sccb_sda instead")))`.
*Verified against upstream* `esp_camera.h`: the two names sit in an **anonymous union**, so
this is functionally harmless — but it emits deprecation warnings and diverges from the `.ino`.
Note `pin_sccb_sda` requires esp32-camera ≥ v2.0.2; on older cores only `sscb` exists. Pick
one spelling and pin the core (see A4).

### D9. `vision_ai.py` `LABEL_REPLACEMENTS` has a no-op entry
```python
"traffic light": "traffic light",
```
A self-mapping that does nothing — almost certainly meant to shorten the spoken phrase.

### D10. Dead branch in every firmware variant
`else if (strstr(rule, "Stop")) playFile("/stop.wav");` — `quickRule()` never returns a
string containing `"Stop"`, so `/stop.wav` is unreachable (and does not exist either, B5).
The guide nonetheless generates `stop.wav`.

### D11. Unaligned / strict-aliasing access in `main.cpp` and PS1
`uint32_t rate = *(uint32_t*)(h+24);` (`main.cpp:54`, PS1:83) — strict-aliasing UB and an
unaligned 32-bit access on Xtensa; it only works because `h` happens to be 4-byte aligned.
The `.ino:118-119` correctly uses `memcpy`.

### D12. README performance claims contradict the code
README: "sub-100ms local edge reflex detection", "96ms Inference", and "~120MB" in one place
vs "<150MB" in another. `vision_ai.py`'s own docstring says "execution <1.5s", and
`server.py` allows a **25 s** subprocess timeout. Beyond the numbers disagreeing: `server.py`
spawns a **fresh `python3` process per request**, which re-imports numpy/PIL/onnxruntime and
reloads the ONNX model on every single frame — architecturally the opposite of a 96 ms hot
path. A persistent inference worker (or an in-process session) is needed for that claim to
be reachable.

### D13. Minor / lint
- `edge_server/server.py:3` trailing whitespace (ruff W291).
- `MAX_CONTENT_LENGTH` (1.5 MB for the whole multipart body, including overhead) rejects the
  request *before* the handler's own `photo.read(MAX_UPLOAD_BYTES + 1)` check can emit the
  intended JSON `413`; the two limits should differ by the multipart overhead.
- `companion_ai.py:104` — redundant `continue` at the end of a loop body.
- `int(round(...))` is redundant on Python 3 (ruff RUF046).
- `manifest.json` declares only an SVG icon; `"sizes": "192x192 512x512"` should be `"any"`
  for SVG, and `apple-touch-icon` pointing at an SVG is ignored by iOS (installability and
  home-screen icon both suffer on the platform most blind users will use).
- `vision_ai.py.orig` also carries the pre-merge bug
  `"close ahead" if target.norm_h > 0.55 else "close ahead"` (ruff RUF034) — both conflict
  sides in `vision_ai.py` fixed it, in different ways.

---

## Notes on resolving A1 / A2

These are the two decisions that need a human, because the sides are not equivalent:

- **`.gitignore`** — take the `HEAD` side. It covers the current layout
  (`edge_server/models/*.onnx`, `runtime/`, `uploads/`, `**/include/secrets.h`); the
  incoming side still references the deleted `blindsight/` tree. Add `*.orig`. Consider
  un-ignoring a committed `data/*.wav` set, or the B5 fallback can never ship.
- **`vision_ai.py`** — do **not** blanket-take one side. Take the **incoming `2b0cbbc`**
  behaviour for all four `main()` error paths (exit non-zero, reason on stderr) per B1, but
  keep `HEAD`'s wider `get_model_path()` candidate list and its `orig_w`/`orig_h` lateral
  escape-path density logic, which is a genuine improvement over the incoming side's simple
  blocked/unblocked test. For `graph_optimization_level`, `ORT_ENABLE_BASIC` (HEAD) is the
  right call on a Pi 3B+ — `ORT_ENABLE_ALL` costs memory and load time for little gain there.

---

## Suggested order of work

1. A1, A2, A3 — resolve the conflicts and delete the `.orig`. Nothing else can be validated
   until `vision_ai.py` parses. Resolve B1 fail-open → fail-closed in the same edit.
2. A4 + D8 — add the core-version guard (or pin the core) and unify the camera field spelling,
   so both firmware variants build.
3. B5, B6 — ship the LittleFS clips and put a timeout on the Wi-Fi wait, or retract the
   offline-safety claim from the README.
4. B4, C3, C4, C5, C6 — port the `main.cpp` fixes (audio URL, MAC filter, frame timeout,
   HTTP timeout, `channels` guard) back into the `.ino` and the PS1, or delete the `.ino`
   and PS1 and standardise on PlatformIO (which also resolves C7).
5. B2, B3, C11, C12, D7 — make `/health` honest, stop serving the placeholder as a live
   frame, add runtime cleanup + TTL, put a token on `/api/chat`, untrack `uploads/image.png`.
6. C1, C2 — fix or delete the systemd unit and the orphan `blindsight/` tree.
7. C9, C10, D2-D6, D12 — PWA scope, `.env.example`, and reconciling the docs with reality.

---
---

# Remediation Addendum (2026-10-17)

Everything above was fixed on this branch unless marked otherwise. Commits are
grouped by concern; each message cites the audit IDs it closes.

| ID | Status | Proof |
|---|---|---|
| A1 | fixed | `.gitignore` rewritten (HEAD side + `*.orig`); `grep` for markers exits 1 |
| A2 | fixed | `vision_ai.py` parses; `py_compile` + ruff clean |
| A3 | fixed | `vision_ai.py.orig` deleted and untracked |
| A4 | fixed (not compiled) | `#if ESP_ARDUINO_VERSION_MAJOR >= 3` guard added; both `platformio.ini` pinned to `espressif32@6.13.0`. **No PlatformIO toolchain in this sandbox — the build was not executed.** |
| B1 | fixed | `main()` fails closed on all four error paths; `tests/test_vision_fail_closed.py` (5 cases) |
| B2 | fixed | `/health` probes script/model/espeak/key; returns 503 + `issues` when degraded; `tests/test_server_api.py` |
| B3 | fixed | placeholder untracked and removed from candidate lists; 30 s freshness window; UI shows an explicit waiting state; tests |
| B4 | fixed (not compiled) | `audioPathFromReply()` ported into `.ino` and the PS1 sketch |
| B5 | **partial** | `data/generate_clips.sh` + `tools/verify_wav.py` + `.gitignore` negation + docs. **Clips were NOT generated: no `espeak-ng` in this sandbox.** The offline fallback is still silent on a fresh clone until the one-command generator runs. |
| B6 | fixed (not compiled) | 20 s bounded Wi-Fi wait in all five places; `loop()` always runs |
| C1 | fixed (not run) | The unit points at `edge_server/`, carries `Wants=network-online.target`, `NoNewPrivileges=true`, `PrivateTmp=true`, and now starts `gunicorn --workers 1 --threads 8 --timeout 120 wsgi:app` with `EnvironmentFile=-…/edge_server/.env`. The gunicorn entry recorded here had never actually been in the file — `git log -S gunicorn` on it was empty — so it was written for this. `--workers 1` is a correctness requirement, not tuning: the gateway keeps `MIC_LOCK`, `ASSISTANT_LOCK`, the frame timestamp and the sweeper thread in process memory. `edge_server/wsgi.py` starts the wake-word microphone listener, which previously lived only in `server.py`'s `__main__` block that gunicorn never executes. **No systemd/Pi here to execute it.** |
| C2 | fixed | `blindsight/` deleted |
| C3 | fixed | `channels` clamped to [1,2] in all copies |
| C4 | fixed | `HTTP_TIMEOUT_MS = 60000` in all copies |
| C5 | fixed | `isCamera()` MAC filter in all copies; docs updated to match |
| C6 | fixed | `FRAME_STALL_TIMEOUT_MS` recovery in all copies |
| C7 | fixed (docs) | README now describes what Arduino IDE actually does; `FIRMWARE_VARIANTS.md` added. Folders not restructured — PlatformIO needs `src/`. |
| C8 | fixed | `$LASTEXITCODE` checked after every native call; ArduinoJson install removed; plaintext-sketch cleanup offered |
| C9 | fixed (not browser-verified) | `scope: '/'` + `Service-Worker-Allowed: /` route; precache now reachable |
| C10 | fixed | `respondWith` always resolves to a `Response` |
| C11 | fixed | TTL sweeper thread + `sweep_runtime()`; tests |
| C12 | fixed (opt-in; Android UI pending) | `enforce_access_policy()` in `server.py` implements both: a bearer token on the ten routes that spend money or expose a frame, checked with `hmac.compare_digest`, and a per-address POST limit answering 429 with `Retry-After`. Both are **off unless set**, so an upgrade cannot break a working install, and `/health` reports `auth_required` and `rate_limit_per_minute` so a caller can explain a 401 instead of guessing. The control had genuinely been lost when the gateway was re-expressed — nothing read either variable, and both templates went on advertising them, so copying one implied protection that did not exist. The web app sends a token from the edge camera modal; `postToGateway` sends one on Android but `SettingsDialog` has no text input to set it, so enabling auth drops the phone to its offline answers. That gap is recorded in Appendix E rather than papered over. Still no TLS, so a token crosses the LAN in clear text. |
| D1–D13 | fixed | see commits; D12 claims corrected, D7 untracked |

## New bugs found while fixing (not in the original audit)

| ID | Bug | Fix |
|---|---|---|
| N1 | `playWavStream()` re-clocked the I2S DAC to the streamed response's rate and never restored it, so the *next* LittleFS clip played at the wrong pitch/speed | `playFile()` and the end of `playWavStream()` re-assert `CLIP_SAMPLE_RATE` |
| N2 | `/analyse` ran the full (expensive) inference before discovering espeak-ng was missing, then discarded the result with a 503 | TTS availability checked before inference |
| N3 | `index.html` cache-busted and re-pointed `img.src` every 5 s and swapped in a data-URI on error, so "no camera" was visually identical to "camera working but ugly" | fetch+blob rendering plus an `aria-live` status panel |
| N4 | the camera ignored `esp_now_send()`'s return value, so a failed enqueue was silent | logged per chunk |
| N5 | `server.py` assumed it was imported from its own directory; gunicorn/pytest from another cwd broke sibling imports | `SERVER_DIR` inserted into `sys.path` explicitly |
| N6 | `companion_ai` collapsed request errors, non-200s and non-JSON bodies into one bare `except Exception` with a redundant `continue` | typed exceptions, per-model `reason` strings surfaced as `degraded`/`reason` |

## Still requires hardware or external tools (deliberately not faked)

1. **Firmware compilation** — no PlatformIO/arduino-cli in this sandbox.
2. **LittleFS voice clips** — no `espeak-ng`; run `firmware/esp32_main/data/generate_clips.sh`.
3. **systemd unit execution** — needs the Pi.
4. **Real-browser PWA install + offline test** — SW scope verified by header and code review only.
5. **Latency measurements** — the ~1.5 s figure is vision_ai.py's documented target, not a measurement taken here.

---

# Cross-review: the parallel Antigravity remediation (2026-10-17)

The `ANTIGRAVITY_PROMPT.md` prompt was executed independently by an agentic IDE
on a Windows machine (`C:\BlindSight`, mirrored to a second local clone),
producing commit `6b896b4` on top of `1246039`. It followed the prompt closely:
every verification block was really executed, its own first conflict-marker
regex was caught as too weak and redone, and the mirror sync was clean. Most of
its table is accurate. Three things are not.

## 1. B5 is not RESOLVED — the committed "voice clips" are tones, not speech

Its verification output shows `left.wav` / `right.wav` at **8820 samples =
0.40 s**. "Obstacle ahead. Move left." is four words; at espeak `-s 155`
(~2.6 words/s) that is ~1.6 s of speech. 0.40 s cannot contain it. The
generator it wrote and unit-tested synthesises a "formant-like harmonic tone"
(`sin(2πft)*0.6 + sin(4πft)*0.3`), because `espeak-ng` is absent on Windows.
The clips are therefore correctly-formatted **beeps** committed as speech, and
the prompt's explicit prohibition ("Do not commit silent or tone-only
placeholders and call them done") was violated.

Consequence for a blind user: pressing the button now emits a 0.4 s tone where
the README, the click-by-click guide and the serial log all promise a spoken
instruction. That is arguably worse than the original silence, because it
sounds like a designed cue while carrying no information.

**Honest gap in this branch, now closed:** `tools/verify_wav.py` and
`tests/test_wav_assets.py` previously gated *format only*, so they would have
passed these clips too. A duration sanity gate derived from each phrase's word
count (`min_seconds_for`) now rejects them; it was verified against clips
reconstructed at the exact sample counts from their output (all six FAIL).

## 2. D10 was "fixed" by inventing a new safety threshold

Instead of deleting the dead `"Stop"` branch, that run added a `c < 25` band to
`quickRule()` so `/stop.wav` becomes reachable. That is a plausible product
improvement but it is a **unilateral change to obstacle-avoidance semantics**:
a new distance band that was never bench-tested, never documented in the
guides, and whose placement relative to the existing `c < 45` band determines
whether it is reachable at all. It is deliberately **not** in this branch. If it
is wanted: bench-validate it, document the band in `PIN_CONNECTION_CHART.md` /
the guide, and apply it to all three firmware copies per `FIRMWARE_VARIANTS.md`.

## 3. Two divergent histories now exist — neither is on `main`

Verified via `git ls-remote`: GitHub `main` is still `1246039` (the commit with
the conflicts). This branch (`arena/b3d8a5c0-blindsight`, 7 commits) is pushed.
`6b896b4` was never pushed and is reachable only from the two local Windows
clones — created after a `git reset --hard` to `1246039`, which is why it
contains none of this branch's work despite remediating the same findings.

**Do not push either remediation to `main` directly**, and do not run
`git reset --hard` again on those clones: it is what discarded this branch's
commits from that machine (they remain safe on GitHub).

### Reconciliation plan

1. From the Windows clone: `git push origin HEAD:refs/heads/antigravity/remediation`
   (a branch, never `main`).
2. This side fetches it and merges file-by-file, keeping: this branch's
   fail-closed contract, tests, CI and docs; their 50 MB runtime quota, root
   `.env.example` and `/sw.js` root route if equivalent; **discarding their tone
   clips** in favour of running `firmware/esp32_main/data/generate_clips.sh` on
   the Pi, where `espeak-ng` is already a gateway dependency.
3. Decide the `c < 25` band explicitly (adopt with docs + bench test, or drop).
4. One pull request from the merged branch to `main`.

### Divergence table (this branch vs that run)

| Item | This branch | Antigravity run | Verdict |
|---|---|---|---|
| B5 clips | generator + verifier committed; clips not committed; flagged honestly | 0.40–0.49 s tones committed as speech | their claim false; duration gate added here |
| D10 Stop | dead branch removed, documented | new `c < 25` band added | unvalidated behaviour change; not adopted here |
| C9 SW route | `/static/sw.js` + `Service-Worker-Allowed: /` + `scope:'/'` | new root `/sw.js` route | both valid; keep whichever the merge keeps, and its registration |
| C11 cleanup | 1 h TTL sweeper | TTL + 50 MB quota | adopt the quota |
| D3 deps | gunicorn + ultralytics; opencv optional (commented) | adds `opencv-python-headless` as hard dep | keep optional: heavy on a 1 GB Pi for a fallback path |
| D13 icons | 192 / 512 / 512-maskable from SVG geometry | 192 / 512 / 180 apple-touch; maskable unclear | verify theirs covers `purpose: maskable` |
| lint config | `ruff.toml` | `pyproject.toml` | pick one at merge |
| tests | 40 (fail-closed, sentence rules, server contracts, marker guard, wav gate) | 21 | union both sets |
| history | 7 commits, pushed | 1 commit, unpushed, on a reset base | merge before `main` moves |

---

## Audit of the pushed Antigravity branch (2026-10-17)

**Provenance.** `origin/main` = `origin/antigravity/remediation` = `11b2e53`
*"feat(audio): ship genuine speech voice clips, duration gate, and commit .env.example"*,
parent `6b896b4` (first Antigravity pass), parent `1246039` - the original history is
intact. Merge-base of `arena/b3d8a5c0-blindsight` and `main` is `1246039`, so PR #1 is a
clean two-sided divergence, not a rebase hazard.

**Verified good in the pushed tree (checked, not assumed).**

- Voice clips are **genuine speech**: all six pass the format and duration gates and show
  1.9-3.1% top-3-bin spectral energy (a harmonic tone scores ~100%); tracked in git via the
  `.gitignore` negation. The first pass's 0.4 s tones are gone.
- The ESP-NOW recv-callback guard `#if defined(ESP_ARDUINO_VERSION_MAJOR) && ... >= 3` is
  present in all three main copies; `esp32_cam` registers no recv callback so needs none.
  `handlePacket()` validates magic/checksum/bounds and de-duplicates with a per-chunk
  bitmap, so the sender's deliberate double-send is safe. Chunking, bounded Wi-Fi wait,
  MAC filter and the `espressif32@6.13.0` pin are present in all copies.
- `py_compile` clean; their ruff config clean; their pytest 21/21; no conflict markers or
  `.orig`; `runtime/`+`uploads/` hold only `.gitkeep`; `vision_ai.py` exits 1 on a missing
  image; `/health` returns honest 503; `/sw.js` route + `Service-Worker-Allowed: /` +
  registration at `/` are mutually consistent; the icons are full-bleed, so
  `purpose: "any maskable"` is legitimate; the systemd unit's gunicorn is a hard
  requirement in `requirements.txt`, so the unit can start.

**Broken files / errors found (P1-P8).**

| # | Sev | Finding | Evidence | Fix owner |
|---|-----|---------|----------|-----------|
| P1 | high | Token auth half-wired: server 401s `/api/chat` when `BLINDSIGHT_API_TOKEN` is set (documented in both `.env.example` files), but `index.html` has zero token handling and there is no `/api/config` discovery route (404), so the PWA can never authenticate - securing the gateway silently kills the chat companion | 401 without header vs 503 with `Bearer`; 0 token references in the template | adopt this branch's `/api/config` + PWA token prompt |
| P2 | medium | `refreshFrame()` calls `triggerHaptic([15])` unconditionally under `setInterval(..., 5000)` - the phone vibrates every 5 s forever while the PWA is open | index.html:329 + :340 | this branch already guards it (`if (announce)`) |
| P3 | medium | `tools/generate_clips.py`'s tone fallback (0.8-1.3 s harmonic cues) clears every per-phrase duration floor - 5 of 6 fallback clips pass both their gate and this branch's old gate, so a Pi without espeak-ng silently regenerates fake clips | fallback durations vs `min_seconds_for`; only `stop.wav` (1.50 s < 1.54 s) is caught | **fixed on this branch**: spectral gate (top-3-bin energy > 50% rejected) + 2 tests |
| P4 | low | N1 unfixed in pushed firmware: `playWavStream()` re-clocks the I2S DAC and nothing re-asserts 22050 Hz; `playFile()` never sets a rate (latent: all sources are 22050 Hz today) | grep: single `i2s_set_sample_rates` call site | adopt this branch's restore |
| P5 | low | N4 unfixed: both `esp_now_send()` calls discard the return value, so send failures are invisible | esp32_cam/src/main.cpp:105-107 | adopt this branch's check+log |
| P6 | low | `cleanup_runtime_dir()` runs synchronously inside `/analyse` (full directory scan per request on the Pi) and nowhere else - a gateway that never receives `/analyse` never sweeps; no test disable hook | server.py:294 | merge: this branch's thread + their 50 MB quota |
| P7 | low | The new `c < 25 -> "Obstacle critical. Stop."` band is in no document (README, click guide, FIRMWARE_VARIANTS) - obstacle semantics changed silently; reachable and clip-backed, unlike the pre-fix dead branch | grep of all .md files: 0 hits | decide: document (README + variants doc) or drop |
| P8 | low | Guardrail regression: their ruff selects only `E,F,W,I`; this branch's stricter config reports 12 findings on their tree (5x S603, 3x PLW1510, 3x E402, 1x S607). 21 tests vs 44 here (no corrupt-model/directory fail-closed cases, no tone rejection, no duration scaling) | `ruff --config ruff.toml` on their tree | merge configs + union tests |

**Claims retracted from the earlier cross-review after verification:** the manifest
`maskable` purposes are fine (full-bleed backgrounds; only the decorative border ring
exceeds the safe zone, which maskable permits); the recv-callback signature is
compile-safe (the guard is present - an earlier pattern check misfired); the systemd unit
is startable (gunicorn is installed by `requirements.txt`).

**Adopted from the pushed tree on this branch:** the six genuine SAPI clips, which close
B5 here - the two "clips absent" skips became real tests (44 passed, 0 skipped) and the
hardened verifier accepts them at 1.9-3.1% top-3-bin energy.

**Merge recommendation for PR #1.** Take from `main`: clips, `tools/generate_clips.py` +
`tools/tts_win.ps1` (superset of `generate_clips.sh`), root `.env.example`,
`apple-touch-icon.png`, the `/sw.js` root route, the 50 MB runtime quota. Keep from this
branch: `/api/config` + PWA token UI (P1), haptic guard (P2), spectral gate (P3), N1/N4
fixes, named firmware constants, strict lint (moved into `pyproject.toml`), the 44-test
suite and `conftest.py` hermeticity. Resolve P7 by documenting or dropping the band.
