# BlindSight — Agent Context & Engineering Guide

This file provides full project context for any AI coding agent working in this repository (`c:/projects/BlindSight`).

---

## 1. Project Overview

BlindSight is a voice-first navigation companion and mobility system for blind and low-vision users, organized across three tiers:

1. **Tier 0 — Hardware / Ultrasonic Reflex (`firmware/`)**
   - **Main ESP32 (`firmware/esp32_main/`)**: ESP32 DevKit V1 + 3x HC-SR04 ultrasonic sensors + PCM5102 I2S DAC + tactile push button (`GPIO 32`). Runs offline ultrasonic safety reflexes (`< 25 cm` critical stop, `25-45 cm` steer left/right, `< 100 cm` caution, `>= 100 cm` clear) clocked at 22,050 Hz.
   - **Camera ESP32 (`firmware/esp32_cam/`)**: ESP32-CAM (AI Thinker) sending QVGA JPEG frames over ESP-NOW (220-byte chunks) or Wi-Fi HTTP.
   - **AP / Setup Mode**: When unconfigured or in setup mode, the ESP exposes Wi-Fi AP `blindsight-setup` with captive portal / web UI at `http://192.168.4.1`.
   - **Firmware Sync Contract**: Always read `firmware/FIRMWARE_VARIANTS.md` before editing firmware. Any behavior change in `esp32_main` must land in all three copies (`firmware/esp32_main/src/main.cpp`, `firmware/esp32_main/BlindSight_Main_ESP32.ino`, and `docs/hardware/Install_BlindSight_Main_ESP32.ps1`), and `esp32_cam` changes must land in both `firmware/esp32_cam/src/main.cpp` and `firmware/esp32_cam/BlindSight_Camera.ino`.

2. **Tier 1 — Edge Intelligence Gateway (`edge_server/`)**
   - Python Flask server on port `5000` (`edge_server/server.py`, `edge_server/jarvis_voice.py`).
   - Serves `/health`, `/analyse`, `/api/latest-frame`, and `/audio/<id>`.

3. **Tier 2 — Native Android Companion App (`app/`) & Web Distribution (`src/`, `public/`, `dist/`)**
   - **Package / Application ID**: `com.blindsight.companion` (Kotlin + Jetpack Compose, `minSdk = 26`, `targetSdk = 36`, `compileSdk = 36`).
   - **Current Version**: `versionName = "1.0.0"`, `versionCode = 38` (defined in `app/build.gradle.kts` and `public/version.json`).
   - **Web / OTA Distribution**: Vite + React 19 landing page & OTA update host deployed on Vercel at `https://blindsightai.vercel.app/`.
     - `public/version.json` and `dist/version.json` drive in-app OTA update checks (`AppUpdateHelper.kt`).
     - `public/BlindSight-v1.0.0.apk` is the primary OTA APK URL (`https://blindsightai.vercel.app/BlindSight-v1.0.0.apk`).

---

## 2. Key Android Source Files

- `app/build.gradle.kts`: App config, `versionCode`, `versionName`, signing configs (`debugConfig`, `release`), Compose/Firebase/Retrofit/OkHttp dependencies.
- `app/src/main/java/com/example/data/repository/CompanionRepository.kt`: Hardware HTTP probing (`autoDiscoverGlasses`, `checkHardwareConnection`, `fetchLatestHardwareFrame`), Groq Whisper STT, Groq LLM, Gemini Multimodal (`gemini-2.0-flash`, `gemini-1.5-flash`), memory facts, and chat history.
- `app/src/main/java/com/example/ui/BlindSightViewModel.kt`: Main state machine, voice/TTS/STT orchestration, tactile actions, hardware connection state, and on-demand `autoScanGlasses()`.
- `app/src/main/java/com/example/ui/BlindSightScreen.kt`: Liquid Glass main UI, audio-reactive Ally face, giant mic button, and minimal "Glasses Connected" / "Glasses Disconnected" status indicator.
- `app/src/main/java/com/example/ui/components/SettingsDialog.kt`: App settings, language/voice/gesture dropdowns, direct `blindsight-setup` connection button, hotspot scan button, and `EspWifiPortalDialog` (in-app `WebView` for `http://192.168.4.1`).
- `app/src/main/java/com/example/service/AppUpdateHelper.kt`: Checks `https://blindsightai.vercel.app/version.json` and downloads/installs OTA APK updates.

---

## 3. Critical Architectural Decisions & Do-Not-Regress Rules

1. **Pure Direct HTTP Sockets Only (Build 31 Model)**
   - In `CompanionRepository.kt` and `AppUpdateHelper.kt`, always use standard `url.openConnection() as HttpURLConnection`.
   - **NEVER** bind sockets via `ConnectivityManager.allNetworks` / `wifiNet.openConnection(url)` / `internetNet.openConnection(url)`. That was tried in Builds 32-36 and broke `blindsight-setup` (`192.168.4.1`) because Android treats Wi-Fi APs without internet as unvalidated networks.

2. **No Manual IP Input Field in Settings**
   - The user explicitly had the manual IP `OutlinedTextField` and "Save" button removed.
   - `CompanionRepository.getGatewayUrl()` defaults to `"http://192.168.4.1:5000"`.
   - Settings provides:
     - **"Connect to blindsight-setup (192.168.4.1)"** button (sets gateway to `http://192.168.4.1:5000` and checks connection).
     - **"Open ESP Wi-Fi Setup Page (192.168.4.1)"** button (opens `EspWifiPortalDialog` with an embedded `WebView` + Reload + Open Browser fallback).
     - **"Scan Hotspot Network for Glasses"** button (triggers `autoScanGlasses()`).

3. **No Background BLE/NSD Auto-Connect Loops**
   - Do not reintroduce passive BLE or mDNS background listeners that call `connectToDiscoveredDevice` automatically; they caused continuous TTS speech oscillation on the device. Scanning must only run on explicit user action.

4. **Clean Home Screen**
   - Keep `BlindSightScreen.kt` free of scanning banners or setup clutter. Only show the subtle **"Glasses Disconnected"** / **"Glasses Connected"** indicator on the home page; keep all scanning and setup controls inside `SettingsDialog.kt`.

5. **Strict Zero Emojis**
   - Do not use emojis anywhere in UI strings, code comments, git commit messages, documentation, or chat responses.

---

## 4. Build, Release, and Deployment Checklist

When shipping a new Android + Web build from `c:/projects/BlindSight`:

1. Bump `versionCode` (and `versionName` if needed) in `app/build.gradle.kts`.
2. Update `public/version.json` with the matching `versionCode`, `versionName`, and `releaseNotes`.
3. Build the Android debug APK:
   ```powershell
   .\gradlew assembleDebug
   ```
4. Copy `app\build\outputs\apk\debug\app-debug.apk` to all distribution targets:
   - `public\BlindSight-v1.0.0.apk`
   - `BlindSight-v1.0.0.apk`
   - `public\BlindSight-testing.apk`
   - `BlindSight-testing.apk`
   - `BlindSight.apk`
   - `public\BlindSight.apk`
5. Build the web bundle and sync `dist/version.json`:
   ```powershell
   npm run build
   Copy-Item "public\version.json" -Destination "dist\version.json" -Force
   ```
6. Commit and push to `origin main` (Vercel auto-deploys from `main`).
7. Verify `https://blindsightai.vercel.app/version.json` returns the new `versionCode` and `https://blindsightai.vercel.app/BlindSight-v1.0.0.apk` returns HTTP 200.
