# BlindSight Glasses (rev-2) — pin-by-pin connection chart

> Applies to the **glasses** build only (3× VL53L0X + toolbox). The cane build
> keeps using `PIN_CONNECTION_CHART.md` + `WIRING_V2_BUCK_AND_TTL.md`; nothing
> there changes. Firmware for this chart: `firmware/esp32_glasses/`.
>
> **Drawn version:** `BlindSight_Glasses_Circuit_v3.html` in this same folder —
> the same pins as schematics, plus the power tree, the ESP32-CAM flashing order,
> the BLE and ESP-NOW contracts, the Raspberry Pi gateway and a pre-power
> checklist. `tools/check_hardware_docs.py` runs in CI and fails the build if this
> chart, that diagram and the firmware stop agreeing about a pin number.
>
> **Spreadsheet version:** `Blindsight_Pin_Connection_Chart.xlsx` in this same
> folder — the same pins, plus a printable tick-off build checklist and a power
> plan. It is *generated* from `BlindSight_Glasses.ino` by
> `tools/make_pin_chart_xlsx.py`; do not hand-edit it. The same CI check fails the
> build if the workbook and the firmware disagree.

## Overview (matches the design render)

```
            [OV2640 camera head]            <-- bridge mount, 75 mm FPC ribbon
   [VL53L0X L]   [VL53L0X C]   [VL53L0X R]  <-- three pods on the frame front
        \             |             /
         +----- I2C bus (SDA/SCL) --+------.
        XSHUT_L      XSHUT_C     XSHUT_R   |
                                           |
   [TOOLBOX on right temple]  <-------------'
     ESP32 DevKit V1  +  ESP32-CAM (AI Thinker)
     PCM5102 DAC + mini amp + speaker
     tactile button on lid
        |
   braided USB-A -> USB-C cable
        |
   [power bank in pocket / belt clip]
```

## Main ESP32 DevKit V1 (inside toolbox)

### Three VL53L0X time-of-flight sensors (one shared I2C bus)

| Sensor | VIN | GND | SDA | SCL | XSHUT (module has onboard pull-up) | I2C address (assigned at boot) |
|---|---|---|---|---|---|---|
| Left (frame left pod, aimed ~15° left) | ESP32 3V3 | common GND | GPIO 21 | GPIO 23 | GPIO 13 | 0x30 |
| Centre (frame centre pod, straight ahead) | ESP32 3V3 | common GND | GPIO 21 | GPIO 23 | GPIO 14 | 0x31 |
| Right (frame right pod, aimed ~15° right) | ESP32 3V3 | common GND | GPIO 21 | GPIO 23 | GPIO 27 | 0x32 |

Rules that matter:

- **VL53L0X does not remember its address.** All three chips power up at
  0x29. The firmware holds every XSHUT low, then wakes the sensors one at a
  time and assigns 0x30/0x31/0x32. The modules have onboard pull-ups on
  **XSHUT and GPIO1**; the ESP32 actively drives XSHUT, so do **not** add the
  external 10 kΩ pulldowns shown in earlier revisions. They are unnecessary
  with a driven XSHUT, and while the ESP32 pin is high-impedance during reset
  they form a divider with the onboard pull-up, leaving XSHUT at an undefined
  level. GPIO1 is unconnected because the firmware polls distance instead of
  using interrupts.
- **SDA/SCL need separate pull-ups to 3V3.** The XSHUT/GPIO1 pull-ups do not
  bias the I²C bus. Verify that the breakouts or another bus device provides
  suitable SDA/SCL pull-ups; if none are present, fit one pair near the ESP32
  (typically 2.2–4.7 kΩ for short 3.3 V wiring). Do not add a second pair
  without checking, because parallel pull-ups can make the bus too strong.
- SDA/SCL are daisy-chained sensor-to-sensor with short jumps; add nothing
  else to this bus. Address assignment runs at 100 kHz; normal ranging uses
  400 kHz and automatically falls back to 100 kHz if a sensor stops ACKing.
  A failed sensor is held in shutdown so it cannot collide at 0x29 with the
  next sensor being addressed.
- Power the sensors from the DevKit **3V3 pin** (total sensor draw ≈ 60 mA,
  well inside the on-board regulator together with the ESP32 itself).
  Do not feed 5 V into a bare VL53L0X module's VDD pin unless your breakout
  has an on-board regulator (most do — check the board: if it says
  "VIN 2.6-5.5 V" you may also use 5 V; 3V3 is always safe).
- Leave the sensor windows **uncovered** (see print doc). A cover glass in
  front of a ToF sensor causes internal reflections and fake short readings.

### PCM5102 / PCM5100 I2S DAC (same pins as the cane build)

| DAC pin | Connection |
|---|---|
| VCC | 3V3 (or 5 V if your module is 5 V-tolerant — check the board) |
| GND | common GND |
| BCK / BCLK | GPIO 26 |
| LCK / LRCK / WS | GPIO 25 |
| DIN | GPIO 22 |
| SCK | unconnected |
| LOUT/ROUT | mini amp (PAM8403-class) → frame speaker or bone-conduction transducer |

### Tactile button (toolbox lid, thumb reach)

| Side | Connection |
|---|---|
| 1 | GPIO 32 |
| 2 | common GND |

Firmware uses `INPUT_PULLUP`; pressed = LOW. One press = one spoken reflex
reading ("Stop" / "Move left" / "Move right" / "carefully" / "clear").

## ESP32-CAM (AI Thinker) + OV2640 — inside toolbox, camera head on bridge

| Item | Connection |
|---|---|
| 5V | toolbox 5 V rail |
| GND | common GND |
| U0R / U0T | USB-TTL adapter **only while uploading**, then disconnect |
| GPIO 0 | to GND **only while uploading**, then disconnect and reset |
| OV2640 head | 24-pin 0.5 mm-pitch FPC, **75 mm**, routed frame channel → bridge mount |

- **470–1000 µF, ≥6.3 V capacitor directly across the ESP32-CAM 5 V and GND**
  (brown-out protection; unchanged rule from the cane chart).
- Camera firmware is **unchanged**: `firmware/esp32_cam/`. It ships JPEG
  chunks to the main ESP32 over ESP-NOW; the main board's firmware filters by
  the camera MAC from `secrets.h`.

## Power arrangement (single rail, single ground)

```
power bank USB-A --braided USB-C--> toolbox entry
   5 V --+-- 1000 µF cap (at the entry, across 5 V/GND)
         +-- ESP32 DevKit 5V/VIN pin
         +-- ESP32-CAM 5V pin   (+ its own 470 µF here)
         +-- mini amp VIN (if 5 V type)
   GND -- common star point inside toolbox; ONE ground everywhere,
          including sensor GND, DAC GND, button GND, cap negatives.
```

- One 5 V rail, one common ground — the v2 buck-converter rule from
  `WIRING_V2_BUCK_AND_TTL.md` carries over: **never split grounds**.
- The braided cable carries up to ~0.7 A peak during speech + camera bursts;
  use ≥24 AWG copper (decent branded cable, not the thinnest giveaway wire).
- If you ever see camera reboots during speech (amp peaks dragging 5 V down),
  move the amp to its own small buck or add a second 470 µF at the amp.
- Budget and bank sizing: `GLASSES_V1_BOM.md` (power table).

## Pre-power checklist

1. Multimeter continuity: 5 V entry ↔ every 5 V pin; GND star ↔ every GND.
2. No continuity between 5 V and GND anywhere (caps will charge slowly —
   measure in diode mode or wait for the reading to settle).
3. I2C scan (any Arduino sketch): before address assignment you should see
   exactly **one** device at 0x29 per sensor you wake manually; after the
   glasses firmware boots, serial shows `online at 0x30/0x31/0x32`.
4. Button press with sensors aimed at a wall at ~20 cm → "Obstacle critical.
   Stop." + stop clip. At ~35 cm → a steer clip. At ~2 m → "Path clear."
