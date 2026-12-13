# BlindSight Glasses firmware (rev-2 wearable)

MAIN ESP32 firmware for the glasses form factor: **3× VL53L0X time-of-flight
sensors** on the frame front, **ESP32-CAM + OV2640 (75 mm ribbon)** and the
ESP32 DevKit in the temple toolbox, PCM5102 DAC + speaker, tactile button on
the toolbox lid, power bank over braided USB-C.

The cane firmware (`firmware/esp32_main/`) is untouched and still valid for
the cane build. This folder is a **variant**, not a replacement.

## Source of truth (v1.5 contract)

Exactly ONE canonical file: `BlindSight_Glasses.ino`. The PlatformIO entry
point `src/main.cpp` is a one-line `#include` wrapper, so the two build
systems can never drift. Any behaviour change lands in the `.ino`.

## Setup (zero-reflash, same as cane v1.5)

1. Flash the sketch (PlatformIO `pio run -t upload`, or Arduino IDE with
   libraries **WiFiManager by tzapu** and **VL53L0X by Pololu** installed).
2. Upload voice clips: `./sync_clips.sh` then `pio run -t uploadfs`.
   (Clips live in git only under `firmware/esp32_main/data/`; the glasses
   `data/` folder is git-ignored — no duplicate binaries.)
3. Power on: the ESP32 opens the **"BlindSight-Setup" captive portal** if no
   saved Wi-Fi (or no reachable edge server). Join it from a phone, pick the
   venue Wi-Fi, enter the edge-server IP + port. Saved in NVS — moving venues
   never needs a reflash. **Hold the reflex button 3 s** any time to reopen
   the portal.
4. The only compile-time setting left is the camera MAC
   (`BLINDSIGHT_CAMERA_MAC`, optional `include/secrets.h`, default
   placeholder must be replaced with your CAM's printed MAC).

## Serial boot expectations (115200)

```
VL53L0X LEFT: online at 0x30
VL53L0X CENTRE: online at 0x31
VL53L0X RIGHT: online at 0x32
MAIN MAC: xx:xx:...   <- copy into the camera sketch
```

Any `no answer at 0x29`, `init failed`, or `did not ACK` line = wiring/solder
fault on that sensor. `DEGRADED: n of 3 ... offline` means the reflex will
advise from the surviving sensors; if all three die it says **"Sensors
offline. Proceed carefully."** and never claims the path is clear.

The firmware now drives all XSHUT lines low **before** starting I²C, wakes one
sensor at a time, and holds a failed sensor in shutdown so it cannot collide at
`0x29` with the next one. Boot/address assignment runs at 100 kHz; normal
ranging tries 400 kHz and falls back to 100 kHz if an assigned sensor stops
ACKing. The serial log names the failing stage and the I²C error (`address
NACK`, `bus error`, `timeout`, etc.). A low SDA/SCL warning before init points
to missing separate I²C pull-ups, a short, or a ground problem; the
XSHUT/GPIO1 onboard pull-ups do not fix those lines.

## What differs from the cane firmware

Sensor layer only:

| | Cane (`esp32_main`) | Glasses (`esp32_glasses`) |
|---|---|---|
| Range sensors | 3× HC-SR04 ultrasonic, TRIG/ECHO pairs, 1 kΩ/2 kΩ echo dividers | 3× VL53L0X ToF on one I2C bus (SDA 21, SCL 23), XSHUT 13/14/27 driven by the ESP32, module pull-ups on XSHUT/GPIO1 only, addresses 0x30/0x31/0x32 assigned at boot |
| No-target / lost read | `pulseIn` timeout → 999 cm | ToF library timeout → 999 cm (same convention); failed init/address checks set `tofOk[i] = false` → 999 cm |
| All sensors dead | n/a | "Sensors offline. Proceed carefully." — never "Path clear" |
| Everything else (portal, Preferences, probes, ESP-NOW, WAV guards, bands 25/45/100) | identical | identical |

The **ESP32-CAM firmware is shared unchanged** (`firmware/esp32_cam/`).

## Wiring quick reference (full chart: docs/hardware/GLASSES_V1_PIN_CHART.md)

- I2C: SDA GPIO21, SCL GPIO23 → all three sensors (daisy-chained).
- XSHUT: L=GPIO13, C=GPIO14, R=GPIO27. The modules carry onboard pull-ups on
  **XSHUT and GPIO1**; do not add external XSHUT pulldowns. GPIO1 is unconnected.
  Verify separate SDA/SCL pull-ups to 3V3: XSHUT/GPIO1 pull-ups do not bias the
  I²C bus.
- VL53 VIN → ESP32 **3V3**, GND common.
- DAC: BCK 26, WS 25, DIN 22. Button: GPIO32 → GND (INPUT_PULLUP).
