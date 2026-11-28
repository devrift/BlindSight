# BlindSight Glasses firmware (rev-2 wearable)

MAIN ESP32 firmware for the glasses form factor: **3× VL53L0X time-of-flight
sensors** on the frame front, **ESP32-CAM + OV2640 (75 mm ribbon)** and the
ESP32 DevKit in the temple toolbox, PCM5102 DAC + speaker, tactile button,
power bank over braided USB-C.

The cane firmware (`firmware/esp32_main/`) is untouched and still valid for
the cane build. This folder is a **new variant**, not a replacement.

## Entry points (keep in sync — 2-copy contract)

| # | File | For |
|---|---|---|
| 1 | `src/main.cpp` | PlatformIO / VS Code |
| 2 | `BlindSight_Glasses.ino` | Arduino IDE (needs "VL53L0X by Pololu" from Library Manager) |

Any behaviour change must land in both in the same commit. The shared
behaviour contract (Wi-Fi bounded wait, ESP-NOW guards, HTTP timeouts, WAV
guards…) lives in `firmware/FIRMWARE_VARIANTS.md`.

## What differs from the cane firmware

Only the sensor layer:

| | Cane (`esp32_main`) | Glasses (`esp32_glasses`) |
|---|---|---|
| Range sensors | 3× HC-SR04 ultrasonic, TRIG/ECHO pairs, 1 kΩ/2 kΩ echo dividers | 3× VL53L0X ToF on one I2C bus (SDA 21, SCL 23), XSHUT 13/14/27 with 10 kΩ pulldowns, addresses 0x30/0x31/0x32 assigned at boot |
| No-target reading | `pulseIn` timeout → 999 cm | ToF timeout / range-status 4-5 → 999 cm (same convention) |
| All sensors dead | n/a (ultrasonic has no init step) | reflex says **"Sensors offline. Proceed carefully."** — never "Path clear" |
| Everything else | identical | identical (bands 25/45/100 cm, clips, ESP-NOW, gateway upload) |

The **ESP32-CAM firmware is shared unchanged** (`firmware/esp32_cam/`) — the
camera still ships JPEG chunks to the main ESP32 over ESP-NOW.

## Build & flash (PlatformIO)

1. `cp include/secrets.example.h include/secrets.h`, then edit SSID, password,
   Pi host/port and your ESP32-CAM MAC.
2. Build & upload: `pio run -t upload`.
3. Sync voice clips from the single source of truth in git
   (`firmware/esp32_main/data/`, the only committed copies):
   `./sync_clips.sh`, then upload: `pio run -t uploadfs`.
   (The glasses `data/` folder is git-ignored on purpose — no duplicate
   binaries in the repo.)
4. Serial monitor 115200: you must see three lines
   `VL53L0X LEFT/CENTRE/RIGHT: online at 0x30/0x31/0x32`. Any `init FAILED`
   line means a wiring/solder fault — fix before field use.
5. Press the button: `L= C= R=` readings plus the spoken rule.

## Wiring quick reference (full chart: docs/hardware/GLASSES_V1_PIN_CHART.md)

- I2C: SDA GPIO21, SCL GPIO23 → all three sensors (daisy-chained).
- XSHUT: L=GPIO13, C=GPIO14, R=GPIO27, **each with a 10 kΩ pulldown to GND**
  (keeps chips asleep until the boot sequence wakes them one at a time).
- VL53 VIN → ESP32 **3V3**, GND common.
- DAC: BCK 26, WS 25, DIN 22. Button: GPIO32 → GND (INPUT_PULLUP).
