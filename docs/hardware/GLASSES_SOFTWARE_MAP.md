# BlindSight Glasses — software map (who talks to whom, and what happens when a link dies)

> Plain-language map of every audio/video/config path in the rev-2 glasses
> system, and the honest fallback for each. Built from the builders' ask:
> "audio output from the phone", "app can see the camera", "work on BT if
> Wi-Fi fails", "never nothing-works".

## The four links

| Link | Transport | Carries | If it dies |
|---|---|---|---|
| L1 reflex | none (on-glasses) | VL53L0X → ESP32 → local speaker clips | cannot die offline; if all 3 sensors dead the glasses SAY so ("Sensors offline. Proceed carefully.") |
| L2 camera→Pi | ESP-NOW JPEG chunks (ESP32-CAM → ESP32 → Pi /analyse) | frames + AI scene answers | glasses keep reflex; app says "vision not connected", never guesses |
| L3 phone↔glasses | **BLE (Nordic UART)** | reflex events phone-ward; Wi-Fi/edge config glasses-ward | everything else still works; phone chip shows "BT glasses: Failed/Idle" honestly |
| L4 phone↔Pi | Wi-Fi LAN HTTP | /api/latest-frame (camera view), /api/chat, /api/tts | camera view shows "edge server not reachable (URL)"; companion falls back to on-device answers |

## Audio: three independent speakers, by design

1. **On-glasses speaker** (safety primary): reflex clips play locally with
   zero network. Never depends on phone or Pi.
2. **Phone earphones via BLE**: every reflex decision is notified as
   `{"t":"reflex","rule":"..."}`; the Android app speaks it through the
   user's own earphones (TtsHelper). Works with Wi-Fi OFF, Pi OFF.
3. **Phone speaker via web app**: companion/vision replies already speak in
   the PWA (Web Speech), 7 languages.

Rule: paths 2 and 3 are REDUNDANCY, never replacements for path 1.

## Camera view in the apps

- Web PWA: header video button → EdgeCameraModal polls
  `{edge}/api/latest-frame` every 1.2 s while open; states are real probes
  (connecting / live+timestamp / no-frame-yet / unreachable+URL).
- Android: gateway frame pipeline already exists (UiState.latestFrameBytes).
- Source of frames: ESP32-CAM → ESP-NOW → ESP32 → Pi `/analyse` stores
  `runtime/latest.jpg`, served by `/api/latest-frame` (CORS open).

## Wi-Fi that never leaves the user stranded (the field complaint, fixed 3 ways)

1. **BLE provisioning**: phone app writes SSID/pass/edge-IP over BLE while
   staying on its OWN network/data. No more "join BlindSight-Setup and lose
   the internet".
2. **Captive portal fallback** (no app needed): opens only when saved Wi-Fi
   or edge server is unreachable; auto-closes after 3 min; button-hold 3 s
   reopens it any time.
3. **Background reconnect**: Wi-Fi drops → silent retry every 30 s; reflex
   never blocks on it.

## What needs a Pi reflash?

Nothing today. The edge server already serves every route the v1.5 firmware
and both apps use: `/health`, `/analyse`, `/audio/<id>`, `/api/latest-frame`,
`/api/chat`, `/api/tts`. Reflash only when a NEW edge route is added (e.g. a
future `/api/events` relay for iPhone-over-Wi-Fi reflex audio).

## Weight ↔ software note

The V2 pendant move (docs/hardware/GLASSES_V2_MECHANICAL.md) changes NO
software: pins, ESP-NOW, BLE and clips are identical whether the toolbox
lives on the temple or at the nape.
