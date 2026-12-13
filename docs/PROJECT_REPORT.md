# BLINDSIGHT

## A Voice-First, Three-Tier Navigation and Awareness Companion for Blind and Low-Vision Users

Project Report — Science Exhibition / Academic Project Review

Category: Novel solution / indigenous design to a problem or challenge

Sub-theme: **Artificial Intelligence (AI) for Better Life**

Submitted by: **Aagastaya Verma & Lavyansh Verma**, Class 9

Guide / Mentor: **Rumpa Dutt**

Institution: **DAV Public School, East of Loni Road**

Academic Year: 2026–27

Source repository: github.com/devrift/BlindSight — MIT License

<!-- pagebreak -->

## Certificate

> This is to certify that the project entitled **"BlindSight — A Voice-First, Three-Tier Navigation and Awareness Companion for Blind and Low-Vision Users"** is a bona fide record of project work carried out by **Aagastaya Verma & Lavyansh Verma** during the academic year 2026–27, under my supervision. The work embodied in this report is original and has not been submitted elsewhere for the award of any prize or degree.
>
> **Rumpa Dutt, Mentor** — [Date & Place]

## Declaration

> We declare that this report describes our own work; that every hardware measurement, field test and software result stated here is genuine; that all external sources are acknowledged in Section VII; and that the limitations of the system are stated openly in Section VI and Appendix E, as a mobility aid must never over-promise.
>
> — **Aagastaya Verma & Lavyansh Verma**

## Acknowledgements

> We thank our mentor **Rumpa Dutt** for guidance and patience through every field-test failure; **DAV Public School, East of Loni Road** for its facilities; my family and the volunteer testers whose blunt feedback — "the mic opens for one second then stops" — shaped versions 2 through 3.3; and the open-source communities whose work this project stands upon: Espressif, Ultralytics, the Flask and edge-tts maintainers, the React and Kotlin ecosystems, and the MDN contributors.

## Abstract

> BlindSight is an affordable mobility aid for blind and low-vision pedestrians that speaks instead of showing. It combines three independent safety tiers: a network-free distance reflex on an ESP32 that commands "Stop" under 25 cm and steers the user between 25 and 45 cm, demonstrated on ultrasonic hardware and designed for the VL53L0X laser glasses; an offline edge-vision tier on a Raspberry Pi running a YOLOv8-nano ONNX model at roughly 1.5 seconds per frame; and a cloud companion — a voice-first progressive web app with a native Android shell — offering tap-to-speak microphone control, conversational scene questions, personal memory and four reply languages (English, Hindi, Punjabi and Bengali) in human-sounding neural voices. One design rule governs the whole system: a mobility aid must fail loudly, never optimistically. The work was validated with up to 93 automated tests at its v3.3 delivery, continuous integration on every push, cloud-compiled Android builds, and iterative field trials on real Android, iPhone and Windows devices that exposed and fixed ten genuine defects. All code, firmware contracts and audit trails are public under the MIT licence. The work is presented under the sub-theme "Artificial Intelligence (AI) for Better Life": intelligence that serves the pedestrian, not the other way round.

## Contents

- I. Title
- II. Nature of Work
- III. Rationale
- IV. Scientific Principles / Concepts
- V. Materials Used
- VI. Procedure / Description (including Future Scope)
- VII. References
- Appendix A — Companion HTTP API reference
- Appendix B — Voice command table
- Appendix C — Bill of materials
- Appendix D — Testing, CI and field-validation summary
- Appendix E — Honest limitations and bench-pending items

<!-- pagebreak -->

## I. Title

BLINDSIGHT — A Voice-First, Three-Tier Navigation and Awareness Companion for Blind and Low-Vision Users.

## II. Nature of Work

Novel solution / indigenous design to a problem or challenge ✔

(The project also applies basic principles of science — acoustics, radio propagation, neural networks — but its primary character is an original engineered response to an unmet accessibility need.)

## III. Rationale

Blind and low-vision pedestrians still rely overwhelmingly on the white cane and, where affordable, guide dogs. Both report only what they touch: overhead branches, glass panels, knee-level hazards and moving objects remain invisible until contact. Commercial electronic travel aids exist but cost hundreds to thousands of dollars, placing them out of reach in the regions where most of the world's visually impaired people live. Meanwhile the smartphone a user already owns carries microphones, speakers and radios that remain almost entirely unused as a mobility aid.

BlindSight closes this gap with an affordable, voice-first companion built from commodity parts. It speaks what it sees, warns before contact, answers questions about a scene on demand, remembers personal facts such as "my bus stop is near the temple", and works in four reply languages: English, Hindi, Punjabi and Bengali. Because it is a mobility aid, it obeys one rule above all others: fail loudly, never optimistically. Every tier reports its true state; no endpoint serves placeholder, stale or synthesised data as a live observation; a missing model, missing speech engine or missing API key produces an honest, spoken error instead of a confident lie.

## IV. Scientific Principles / Concepts

- **Ultrasonic time-of-flight ranging (Tier 0).** Three HC-SR04 sensors emit 40 kHz pulses; distance equals the speed of sound multiplied by echo time, divided by two. A network-independent reflex on an ESP32 speaks "Stop" under 25 cm and steers left or right between 25 and 45 cm, so protection survives total Wi-Fi or cloud outage.
- **Low-latency device-to-device radio (ESP-NOW).** Connectionless ESP32-to-ESP32 frames carry head-camera JPEGs in checksummed, de-duplicated 220-byte chunks with stall recovery, keeping the camera wire-free.
- **Edge machine vision (Tier 1).** A YOLOv8-nano convolutional neural network, exported to ONNX, runs in an isolated subprocess on a Raspberry Pi 3B+ at roughly 1.5 s per frame, detecting objects with no internet connection.
- **Vision-language models (Tier 2).** A camera frame plus the user's spoken question reach a cloud model only when the user asks, producing natural-language scene descriptions and conversational answers.
- **Speech technology.** Browser Web Speech API provides tap-initiated recognition in the web companion, and Android's `SpeechRecognizer` handles the native app's tapped utterance; there is no continuous wake-word listener. Neural text-to-speech (Microsoft neural voices via edge-tts) is rendered once on the gateway so every device hears the same human voice; espeak-ng is the offline fallback; on iPhone, where no browser exposes continuous listening, the app routes dictation through the system keyboard and says so out loud.
- **Progressive Web App plus native shell.** One voice-first codebase serves Android, iPhone and desktop; a Kotlin WebView shell adds a launcher icon, native microphone and camera permission prompts, and scoped self-signed-certificate trust for home networks.
- **Fail-closed engineering.** Bounded Wi-Fi waits, HTTP timeouts of at least 60 s, WAV format-and-spectrum verification of firmware audio clips, atomic state writes with quarantine of corrupt files, and an honest `/health` endpoint that reports the real state of every tier — including that a template placeholder is not an active key. The gateway is **open by default**, with optional token authentication and per-client rate limiting that must be configured explicitly; see Appendix E.

## V. Materials Used

- ESP32 DevKit V1 head unit; ESP32-CAM head camera; 3× HC-SR04 ultrasonic sensors; PCM5102 I2S DAC with speaker; tactile button; buck converter and power bank.
- Raspberry Pi 3B+ with camera module (edge-vision gateway).
- Android phone and any modern browser (companion PWA); Android shell APK built in the cloud.
- Software: Python 3 with Flask and gunicorn (gateway generation), ONNX Runtime, YOLOv8n, edge-tts; TypeScript with React and Vite plus a Kotlin Jetpack Compose Android app (current generation); vanilla-JS service worker for offline use; PlatformIO and Arduino frameworks for firmware; GitHub Actions for continuous integration and cloud APK compilation.

## VI. Procedure / Description

- **Reflex tier construction.** Firmware samples three ultrasonic sensors, maps distance bands (stop / steer / careful / clear) to pre-generated LittleFS voice clips played over I2S, and filters ESP-NOW frames by sender MAC so only the head camera is trusted. Three synchronised firmware entry points (PlatformIO, Arduino IDE, no-terminal installer) are held behaviourally identical by a written contract of twelve audited behaviours; the platform is pinned to espressif32@6.13.0 with a version guard that also compiles on core 3.x.
- **Edge-vision tier construction.** The Pi gateway captures frames, runs ONNX detection in a sandboxed subprocess, and exposes the results over plain HTTP on the home network — `server.py` binds `0.0.0.0:5000` with no TLS and no route checks a token, so anyone who can reach the Pi can use it. Per-request media is swept hourly and capped at 50 MB; conversation state is written atomically and quarantined if ever corrupt.
- **Companion tier construction.** A voice-first interface opens the microphone only after a tap on the orb, then returns to idle after the result or error; it never re-arms itself and has no automatic "hey BlindSight" wake word. It keeps conversation memory (24 turns stored, 8 sent per request), up to 20 personal facts, and four reply languages (English, Hindi, Punjabi, Bengali) with script-following detection — Devanagari input answers in Hindi even against a saved preference. All local commands work with no internet.
- **Voice-quality iterations (v1 → v3.3).** Field trials on real devices exposed and fixed successive failure classes: recognition is now scoped to one explicit tap, so a result or error never starts another session; finals-only results and an optional noise gate keep room noise out; robot browser voices were replaced by gateway-rendered neural voices; and version 3.3 removed the Android audio-focus defect in which a start-up beep stole the microphone from the speech recognizer about one second after it opened.
- **Cross-platform hardening.** iPhone cannot grant any web app continuous listening, so the app detects this and switches to an honestly spoken dictation flow; iOS audio is unlocked on first touch; the Stop button silences neural audio as well as browser speech; token entry moved from browser popups (invisible in home-screen apps) to an inline settings field; notch, safe-area and soft-keyboard layout traps were fixed; a native Android shell now provides launcher presence and proper permission prompts.
- **Testing and validation.** At the v3.3 delivery the repository carried 93 automated tests covering fail-closed vision contracts, API contracts, memory integrity, WAV anti-fake gates and mobile platform contracts; continuous integration ran lint, JavaScript syntax checks, WAV verification and the test suite on every push, while a second workflow compiled the Android APK on cloud runners. Firmware copies were audited line-by-line against their twelve-behaviour contract. Field validation ran on Android, iPhone and Windows across multiple rounds.
- **Deployment.** A PowerShell installer flashes the main ESP32 without a terminal, `edge_server/setup_local_ai.sh` prepares the Pi's local models, `edge_server/blindsight-voice.service` keeps the gateway running under systemd with `NoNewPrivileges` and `PrivateTmp`, and plain-English quick-start and install guides make the system usable by non-programmers. Three claims this bullet used to make are not in the repository and have been withdrawn: there is **no Windows batch starter** (the only `.bat` file is the Gradle wrapper), **no script generates a self-signed certificate** (no TLS code exists anywhere in the tree), The unit now starts `gunicorn --workers 1 --threads 8 --timeout 120 wsgi:app` through `edge_server/wsgi.py`; `gunicorn` had been declared in `edge_server/requirements.txt` for a long time with nothing invoking it, and this bullet claimed a gunicorn service that did not exist. One worker is a requirement rather than a tuning choice: the gateway keeps the last vision description, the frame timestamp, `MIC_LOCK`, `ASSISTANT_LOCK` and the hourly sweeper thread in process memory, so additional workers each get their own copy and the locks stop locking. `wsgi.py` and `python server.py` share one startup policy: neither starts a continuous wake-word microphone loop, and capture happens only when a client explicitly calls `/api/listen` or `/api/transcribe`. `python server.py` still runs Flask's own development server for a bench test.
- **Current code generation.** The companion is being re-expressed as a TypeScript React PWA with a Kotlin Compose Android app, keeping the same tier architecture, firmware and safety contracts while modernising the client stack.
- **Future scope.** On-device speech and vision models for fuller offline operation, if they can be made reliable without background capture; bench certification of both ultrasonic and laser distance thresholds; more reply languages; a signed Play Store release; and integration of smarter canes or haptic feedback bands.

## VII. References

- Espressif ESP-IDF and ESP-NOW documentation; esp32-camera driver reference (SCCB pin naming and version guards).
- Ultralytics YOLOv8 and ONNX Runtime model-export documentation.
- MDN Web Docs: Web Speech API, Service Workers, Secure Contexts; W3C WAI-ARIA authoring practices for accessible live regions.
- edge-tts project documentation (Microsoft neural voices); OpenRouter API documentation (vision-language model access).
- Flask deployment guides; React, Vite and Kotlin Jetpack Compose documentation; GitHub Actions documentation.
- Project's own engineering records: `docs/REPO_AUDIT.md` (full audit trail), `docs/ANDROID_APP.md` (Android shell guide), `firmware/FIRMWARE_VARIANTS.md` (three-copy firmware contract).

<!-- pagebreak -->

## Appendix A — Companion HTTP API Reference

| Route | Method | Auth | Purpose |
|---|---|---|---|
| `/` | GET | – | Voice-first PWA shell (screen-reader first-class) |
| `/health` | GET | – | Honest tier status, open issues, version; 503 when degraded |
| `/api/config` | GET | – | Whether a token is required; frame freshness limit |
| `/api/prefs` | GET / POST | POST: token | Reply language and voice preference plus options |
| `/api/tts/voices` | GET | – | Neural voice catalogue for the current language |
| `/api/chat` | POST | token | Prompt plus optional camera frame; reply with audio URL; 429 when rate-limited |
| `/api/latest-frame` | GET | token | Freshest camera JPEG (≤30 s); 404 when none — never a placeholder |
| `/analyse` | POST | – | Multipart image through Tier 1; summary plus audio |
| `/audio/<id>` | GET | – | Rendered reply audio (neural MP3 preferred, espeak WAV fallback) |
| `/sw.js` | GET | – | Service worker with root scope header |

## Appendix B — Voice Command Table

| Say | Effect | Works offline |
|---|---|---|
| tap the orb, then ask a question | One tapped utterance, then the microphone closes | No |
| describe / what is around me | Forces a camera-frame description | Vision tier only |
| remember that … | Stores a personal fact (max 20) | Yes |
| what do you remember / forget … | Recalls or removes facts | Yes |
| language hindi / punjabi / bengali … | Changes reply language and voice | Yes |
| read status | Speaks the live health summary | Yes |
| clear chat / start over | Resets conversation history | Yes |
| stop / help | Silences the assistant / reads commands | Yes |

## Appendix C — Bill of Materials

| Component | Tier | Role |
|---|---|---|
| ESP32 DevKit V1 | 0 | Ultrasonic reflex, clip playback, ESP-NOW receiver |
| 3× HC-SR04 | 0 | Centre, left and right distance sensing |
| PCM5102 DAC + speaker | 0 | Voice clip output |
| ESP32-CAM | 0→1 | Head-camera JPEG uplink over ESP-NOW |
| Raspberry Pi 3B+ | 1 | Gateway, edge ONNX vision, neural TTS rendering |
| Pi camera module | 1 | Scene frames for detection and cloud questions |
| Android phone / browser | 2 | Tap-to-speak companion, memory, languages |
| Android shell APK | 2 | Launcher icon, native permissions, cert trust |

## Appendix D — Testing, CI and Field-Validation Summary

- 93 automated tests at the v3.3 delivery: fail-closed vision contracts, HTTP API contracts, companion memory integrity, WAV format-and-spectrum anti-fake gates, PWA shell accessibility contract, mobile platform contract, repository hygiene guards.
- Continuous integration on every push: lint, JavaScript/TypeScript build checks, WAV verification, test suite; a separate workflow compiles the Android APK on cloud runners and publishes it as a downloadable artifact.
- Firmware contract audits: all three main-firmware copies and both camera copies verified line-by-line against twelve audited safety behaviours (bounded Wi-Fi wait, callback version guard, MAC filtering, audio-path correctness, timeouts, stall recovery, channel guards, aliasing-safe header parsing, sample-rate re-assertion, stop-band mapping, modem-sleep disable, SCCB spelling).
- Field rounds on real hardware: Android (wake word, hands-free, install), iPhone (dictation flow, audio unlock, home-screen install), Windows localhost testing; each round's defects were fixed and pinned by regression tests.
- A second workflow compiles all three ESP32 firmware variants (main, camera, glasses) on every push that touches firmware, so a syntax error or a wrong library call can never reach a flashing session. Compiler failures are re-emitted as check annotations because Actions logs are unreachable from some school networks.
- The full edge-gateway regression suite (`tools/test_edge_server.py`) runs in CI on every push. They pin the honesty contract: a crash, a missing model or an empty reply may never be reported as a clear path, `success` may only be true when inference actually ran, a failure must select the cautious audio clip, and no audio route may be talked into serving a file outside its directory.
- The Android build is published automatically: CI writes the APK and a generated `version.json` (monotonic `versionCode`, real file size, source hash) so installed devices can detect and download an update from the same site that serves the project. Publishing is skipped when the app sources are unchanged, which keeps a 23 MB binary out of git history on documentation-only changes.
- Safety audit of the final delivery: five separate code paths were found reporting an unverified path as clear — the edge gateway's exception handler (reached on every request because of one missing `import json`), its missing-model branch, the web app's empty-reply and failed-request branches, and the Android app's blank-reply branch in four languages. A sixth invented a "nearest crossing is 50 metres ahead" figure from a hardcoded number in a function that only knows GPS, street and compass heading. All six were corrected to state the failure plainly, and the first four are now pinned by tests.

## Appendix E — Honest Limitations and Bench-Pending Items

- No automatic wake word on any platform. Android and the web companion open the microphone only after an explicit tap. iPhone and iPad cannot grant a web app continuous listening, so their supported flow is spoken dictation through the system keyboard.
- Distance band thresholds (25 / 45 / 100 cm) and the ~1.5 s Tier-1 frame latency are measured-class values awaiting a formal bench session. The bands are the same for both sensor variants, so they are not ultrasonic-specific.
- Browser tap-to-speak recognition needs a Chromium-class browser, network access, and an open page; there is no always-on browser recognition.
- Neural voices require outbound internet on the gateway; offline operation falls back to espeak-ng or browser voices.
- **The gateway serves plain HTTP, and the repository contains no TLS code at all.** This bullet previously described a one-time self-signed certificate warning on phones; there is no certificate, because nothing generates one and `server.py` calls `app.run(host="0.0.0.0", port=5000)` with no `ssl_context`. Two consequences follow from browser rules rather than from our code. A phone browser only exposes the microphone and camera in a *secure context* — `localhost` or HTTPS — so over `http://<Pi-IP>:5000` a web visitor cannot record speech or capture a frame at all. And an HTTPS page is forbidden from calling an HTTP origin, so the Vercel-hosted web app cannot reach a home gateway even in principle until the gateway serves HTTPS. The Android app is unaffected: its manifest sets `usesCleartextTraffic="true"` and its saved gateway URL is `http://`.
- **The gateway is open by default, and there is still no TLS.** Any device that can reach the Pi can call every route, spend the `GROQ_API_KEY` it holds, and read the frames it keeps. `BLINDSIGHT_API_TOKEN` and `BLINDSIGHT_CHAT_RATE_LIMIT` were documented in `.env.example` for a long time and read by nothing at all, so setting either changed nothing while looking like protection — worse than absent. **Both are implemented now** in `server.py`'s `enforce_access_policy()`, and both stay off unless a real value is set, so upgrading cannot break a working install. The token guards the ten routes that spend money or expose something private and leaves `/health` open, so a status check can still tell "offline" from "wrong token"; the limit caps POSTs per minute per address and answers 429 with a `Retry-After` header, exempting GETs because the camera view polls `/api/latest-frame` about fifty times a minute. CI now fails if either variable is listed while unenforced, or enforced while undocumented.
- **The gateway can now actually be closed to the phone.** The web app has always been able to send a token — the edge camera modal has a field beside the address, stored in `localStorage` and never in a `VITE_` build variable, because Vite inlines those into the public bundle. The Android app had the sending code but no way to configure it: `SettingsDialog` offered a preset button for the address and no editable text input at all, so enabling auth silently dropped the phone to its offline answers. It now has a gateway section with an address field and a masked token field with a show toggle, saved through a single `postToGateway` choke point and deliberately nowhere else — two other call sites post straight to `api.groq.com` and would hand the gateway's token to a third party, and the frame fetch scans arbitrary LAN hosts such as `192.168.4.2/capture`. Only whether a token is configured enters the UI state, never the token itself, and the field is write-only: blank keeps the saved value and a separate button clears it. The gateway warns at startup below 16 characters and never prints the value. It also no longer crashes on a non-ASCII token: `hmac.compare_digest` raises `TypeError` on non-ASCII `str`, so an accented or smart-quoted token turned every protected route into a 500 rather than a 401; both sides are encoded to bytes first, which stays constant-time. A token is still not encryption — without TLS it crosses the LAN in clear text — and a client with no token now gets an explicit 401 with offline answers that say they are offline.
- ESP-NOW range is room-scale; the JPEG uplink is best-effort with stall recovery, not a video stream.
- Two live API keys were committed to this repository and shipped inside every APK the pipeline published: a Groq key and a Google Gemini key, each stored as a backwards string literal with `.reversed()` applied at runtime. That defeats a prefix-based secret scanner, because reversing moves the vendor prefix to the end of the stored text - `AQ.` becomes `.QA`. Both are removed from the source; both remain in Git history and must be revoked at the provider, since deleting a line does not un-publish a credential. The Android app now carries no model key at all: it asks the Raspberry Pi gateway, which holds `GROQ_API_KEY` in its own environment and answers on `/api/llm` and `/api/transcribe`. Camera frames travel to `/api/llm` as an image field, so a keyless phone can still ask "look into my camera"; the gateway uses its own Groq or Gemini key and marks the reply with `image_attached` only when a vision provider received the frame. Without a reachable gateway and without a key typed into settings, chat falls back to the offline answers and vision reports that it cannot look. `tools/check_secrets.py` now gates CI, checking the plain, reversed, base64 and hex rendering of every tracked line, flagging any long literal with `.reversed()` applied, and self-testing its own detections first so a scanner that quietly stops detecting is itself a build failure.
- **In-place updates need a stable certificate, and the updater must admit when it cannot prove one.** Earlier CI runs regenerated the debug keystore every time, so Android would not install one published build over another. The workflow now restores one stable signing key from the encrypted GitHub Actions cache, serialises builds that use it, and publishes the APK's certificate fingerprint in `version.json`. The app compares that with its own certificate before downloading and, on a mismatch, explains that an old build needs a one-time uninstall/reinstall and warns that this deletes saved memories and settings. An unreadable certificate is not treated as a conflict. Builds published before stable signing still require that migration; builds signed afterwards can update in place.
- The microphone opens only after a tap on the orb. A recognizer result or error never starts another session, and `SpeechRecognizerHelper` builds its intent with `EXTRA_PREFER_OFFLINE = false`, so that tapped utterance is streamed to Android's speech recognition service rather than kept on the device. Listening pauses while BlindSight speaks or processes. The app declares no foreground-service permission and never calls `startForeground()`, so nothing is captured once it leaves the screen.
- The glasses variant (three VL53L0X laser time-of-flight sensors, BLE link to the phone, 60–80 g two-shell frame) is designed, documented and compiled in CI, but it was not physically assembled for this exhibition; the demonstrated reflex tier ran on the HC-SR04 ultrasonic board described in Appendix C. Its distance bands, wiring and failure wording are specified in `docs/hardware/`: `GLASSES_V1_PIN_CHART.md` gives every pin in table form and `BlindSight_Glasses_Circuit_v3.html` draws the whole system — the three sensors on one I²C bus with separate XSHUT lines, onboard pull-ups on XSHUT/GPIO1 (not SDA/SCL), and a separate SDA/SCL pull-up check. The firmware holds all XSHUT lines low before starting I²C, returns a failed sensor to shutdown so it cannot collide at 0x29, logs the actual I²C error, addresses sensors at 100 kHz, and tries 400 kHz for ranging with a 100 kHz fallback. The diagram also covers the ESP32-CAM's power and flashing requirements, the power tree and star ground, the BLE and ESP-NOW contracts, and the Raspberry Pi gateway. That diagram did not exist before this revision; the repository's only circuit drawing was the cane's, and nothing at all diagrammed the Pi. A spreadsheet of the same pins, `Blindsight_Pin_Connection_Chart.xlsx`, did exist — and it described the superseded build: three HC-SR04 ultrasonic sensors with GPIO 13/14/27 wired as TRIG outputs, three ECHO lines through soldered voltage dividers into GPIO 34/35/39, and the sensors on the 5 V rail. Those pins are now the VL53L0X XSHUT lines, the dividers must not be built, the sensors run from 3V3, and the workbook never mentioned the I²C bus every reading arrives on. No tool read the file and no document linked to it, so nothing compared it with anything; it was also the most persuasive artefact in the folder, because a spreadsheet looks like a build sheet. It is now generated from the sketches by `tools/make_pin_chart_xlsx.py`, linked from the README, the quickstart and the pin chart, and compared against the firmware by the same CI check — cell content, not file bytes, since compressed output varies with the zlib build. `tools/check_hardware_docs.py` now runs in CI and compares the diagram's pin table and quoted constants against the `#define`s in `BlindSight_Glasses.ino` and against the clip text pinned by `tools/verify_wav.py`, so a diagram that drifts from the firmware fails the build. It holds no hardcoded pin numbers of its own: it reads them from the sketches.
- Android BLE scanning needs a different permission set per platform version (BLUETOOTH_SCAN with `neverForLocation` on API 31+, a location permission on API 30 and below); asking for the wrong set returns no scan results and no error, which is now handled and announced.
- The in-app "Demo Walk" simulation is labelled as simulated everywhere it surfaces, including in screen-reader text, and it can no longer mark itself as connected hardware or trigger real alarm tones.
- **The web companion used to blame the visitor when its AI path was unavailable, and the first fix must not become a public-key leak.** There is now a same-origin `api/ai.py` Vercel function: the browser posts to `/api/ai`, the function reads `GEMINI_API_KEY` or `GROQ_API_KEY` from the server-only Vercel environment, and the credential never appears in browser JavaScript, `VITE_` variables, responses or logs. Gemini requests send the key in `x-goog-api-key`, not in a URL query. The browser then falls back to the Pi gateway's `/api/chat`; an HTTPS page against an HTTP gateway is reported as blocked rather than retried. A `503 no_server_key` means the Vercel environment has not been configured, not that the user's speech was unclear. Scene replies are accepted only when the responding service confirms that it received the camera frame. The old direct `queryGeminiDirect` and `queryGroqDirect` browser calls are gone, and CI checks the built bundle for direct provider endpoints and vendor key patterns. Vite no longer exposes the `GEMINI_` prefix, so adding the server key to Vercel cannot inline it into the web build.

**One blocker remains and it is a browser rule, not missing code.** An HTTPS page may not call an HTTP origin, so the Vercel-hosted PWA cannot reach a home gateway at all - not for `/api/health`, not for camera frames, not for answers. Opened from the Pi's own address (`http://<Pi-IP>:5000`) every one of those calls works. The app detects the blocked case and says that the browser refused and what to do about it, rather than reporting a network failure the visitor would retry forever. Two further refusals were added because the gateway's honesty fields make them possible: a reply the gateway produced without a frame to look at (`image_attached: false`) is never spoken, since describing a scene nobody examined is the one thing a mobility aid must not do, and the gateway's own `ok: false` - its assistant engine is not loaded - is reported as that fault rather than passed off as an answer.

The load greeting no longer says "BlindSight ready" unconditionally; with no key and no gateway saved it says describing a scene will not work yet and how to fix it, because a screen reader reads that greeting aloud and announcing readiness for a feature that cannot run is the same defect as a fabricated description, only quieter. `tools/test_edge_server.py` now pins the wiring: the storage key must match `EdgeCameraModal.tsx`, the mixed-content predicate must compare in the right direction (a substring test passed an inverted comparison, so both halves are pinned in order), every declared `GatewayOutcome` must be explained or explicitly recorded as sharing wording, and no call site may bypass the gateway.
- **More than half of several web modules could not be reached from anything.** A cross-file reachability pass over `src` - rooted at the gestures and components `App.tsx` actually calls, plus module-level side effects, then following every `this.` and `ClassName.` edge across files - found 25 of 47 static methods unreachable. Two whole subsystems are in that set: the local `AssistantBrain`, whose only caller `VisionAiService.askCompanion` is itself uncalled, and `ReflexService.triggerReflexAudio`, the only caller of `AudioService.playAudioClip`. The consequence worth stating plainly is that the CI check which scans `assistantBrain.ts` for fabricated safety assurances is guarding a file that does not run today; it is kept because wiring the local fallback in is one of the honest ways to fix the item above. Sixteen of `audioService.ts`'s 27 methods were removed on the strength of the same analysis - a browser recording pipeline nothing ever started, and a speech detour that POSTed to `http://localhost:8000`, an address correct only on the machine running that server and never on a phone, where a stale preference would have cost four seconds of failed fetch before falling back to the browser voice. The file went from 921 to 346 lines and the shipped bundle fell 8 kB, with every method that was reachable before still present and `tsc` clean.
