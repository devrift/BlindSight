# BlindSight Glasses (rev-2) — 3D print & assembly spec

> Matches the design render: three sensor pods on the frame front, OV2640
> head on the bridge, 75 mm ribbon along the right brow into a temple
> toolbox, braided USB-C down to a pocket power bank.
> **Measure your real boards before slicing.** Dimensions below are for the
> common breakout sizes; a 1 mm caliper check beats any document.

## Print settings (whole build)

- Material: **PETG** for frame front, pods, toolbox (heat: face + sun).
  Optional **TPU** nose pads / temple tips.
- Layer 0.2 mm, 4 perimeters, 20–25 % gyroid infill, no supports where the
  pod windows self-bridge (orient pods window-up).
- Wall ≥1.6 mm on the toolbox (screw bosses), ≥1.2 mm on the frame front.
- Print the frame front **bridge-down on the bed, windows facing up** so the
  sensor apertures come out clean without support scars.

## Frame front

| Feature | Spec |
|---|---|
| Sensor pods | 3 pockets, internal **13.5 × 26 × 6 mm** each for a typical VL53L0X breakout (caliper yours); 0.2 mm fit clearance; M2 heat-set or friction fit + one drop of CA on the corners only |
| Sensor windows | **Open apertures, 5 × 5 mm**, no cover glass, no printed grille in front of the sensor window. ToF chips hate cover glass: reflections create phantom close readings |
| Pod aiming | Left pod yawed **−15°**, right pod **+15°**, centre **0°** (build the angles into the pod seats, not by bending wires) |
| Bridge camera mount | Pocket for the OV260/OV2640 head (typical 12 × 12 × 5 mm or 24 × 24 × 6 mm head — measure), lens axis **level with horizon, optional 5° down-tilt** for walking; 2 mm retaining lip + M2 clamp bar |
| Ribbon channel | Semi-circular channel 4 mm wide along the right brow, from bridge to right temple hinge; **strain-relief clip every ~25 mm**; minimum bend radius **8 mm**; **no 90° folds anywhere** — FPC cracks at sharp creases |
| Hinge / temple interface | Right temple carries the toolbox mount: two M2 heat-set inserts, 12 mm apart, on a flat pad |

## Toolbox (right temple)

| Feature | Spec |
|---|---|
| Internal volume | **72 × 36 × 24 mm** (ESP32 DevKit ~55 × 28 and ESP32-CAM ~48 × 27 stacked on 8 mm standoffs; caliper both boards) |
| Walls / lid | 1.6 mm walls, sliding or hinged lid with 4× M2 heat-set; lid carries the **tactile button** (thumb reach, 8 mm hole, button body glued inside) |
| Vents | 3 slots 12 × 2 mm per side wall (ESP32 + CAM run warm) |
| Cable entry | 6 mm hole rear-bottom for the braided USB-C, printed grommet or TPU insert for strain relief |
| FPC entry | 4 mm slot top-front where the 75 mm ribbon enters from the frame channel; glue-free clip, serviceable |
| Mounting | Flat pad + 2× M2 to the temple; add a TPU shim between pad and temple |

## Assembly order

1. Print + deburr everything; test-fit pods and CAM head **before** soldering.
2. Solder 28 AWG silicone pigtails to each VL53L0X: VIN, GND, SDA, SCL, XSHUT.
   The modules already have pull-ups on XSHUT and GPIO1; **remove any 10 kΩ
   XSHUT pulldowns fitted from an older revision** and leave GPIO1 unconnected.
   Do not confuse those pull-ups with the I²C ones: SDA and SCL need separate
   pull-ups to 3V3, so verify them before closing the frame.
3. Seat the three sensors in the pods (aiming angles), route SDA/SCL as a
   daisy-chain L→C→R, plus the three XSHUT wires and the shared VIN/GND pair
   down the right temple channel into the toolbox.
4. Mount the OV2640 head on the bridge; run the 75 mm FPC through the channel
   and clip every strain-relief point. **Do not** kink it at the hinge.
5. Toolbox: standoffs → ESP32 DevKit (bottom) + ESP32-CAM (top), DAC + amp on
   the lid side, speaker wired out to the temple tip.
6. Wire per `GLASSES_V1_PIN_CHART.md`: I2C to GPIO21/23, XSHUT 13/14/27,
   I2S 26/25/22, button 32, one common GND star, 1000 µF at the 5 V entry,
   470 µF at the CAM.
7. Bench test **with the lid off** (checklist below), then close the lid,
   then frame-fit test on a head/mannequin.

## Bench test checklist (before anyone wears it)

- [ ] Serial 115200 shows `VL53L0X LEFT/CENTRE/RIGHT: online at 0x30/0x31/0x32`
      and `I2C: 400 kHz, all assigned sensors ACK`. A 100 kHz fallback message
      is a wiring warning to investigate, not a healthy pass.
- [ ] Any `no answer at 0x29`, `init failed`, or `did not ACK` line identifies
      the failed sensor; the firmware then holds it in shutdown so it cannot
      collide at 0x29 with the next sensor.
- [ ] I2C scan after firmware address assignment sees exactly 0x30/0x31/0x32.
      A stand-alone scanner started before the sketch's wake-up sequence sees
      only 0x29, and it cannot count several devices sharing that address.
- [ ] With power off, verify continuity/shorts on SDA and SCL; with the bus
      idle and powered, both sit near 3V3. XSHUT/GPIO1 pull-ups do not create
      this high level — if SDA/SCL are not pulled up, fit one suitable pair.
- [ ] Wall at ~20 cm → button → "Obstacle critical. Stop." + stop clip.
- [ ] Wall at ~35 cm → a steer clip, direction flips when you move the wall
      from centre-left to centre-right.
- [ ] Wall at ~70 cm → careful clip; ~2 m → clear clip.
- [ ] Unplug one sensor mid-test → next press still advises from the other
      two and serial logs `DEGRADED: 1 sensor(s) offline`.
- [ ] Unplug all three → "Sensors offline. Proceed carefully." (never clear).
- [ ] Camera frame → gateway reply plays through the speaker (with Pi on).
- [ ] 30-minute burn-in: no CAM reboots (if any: add cap / check cable AWG).
- [ ] Sunlight walk: note any phantom readings; VL53L0X is IR-based and strong
      direct sun can add noise — log what you see, do not hide it.

## Honesty notes for the exhibition story

- VL53L0X cone is narrow (~±10–12°); three pods at −15/0/+15° cover a walking
  corridor, **not** a wide fan. Say "three narrow beams", not "radar".
- Reliable range indoors ≈ 1.2 m; the reflex bands stop at 1 m, which fits.
  Outdoors in bright sun, expect reduced reliability — say so if asked.
- The on-glasses tier needs **no internet at all**; the Pi gateway adds
  vision answers when available and the app says honestly when it is not.
