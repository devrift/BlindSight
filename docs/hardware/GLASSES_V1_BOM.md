# BlindSight Glasses (rev-2) — bill of materials, power & weight budget

> Prices are **rough Indian-market ranges seen for hobby parts**; they move
> constantly — treat them as planning ballparks, verify before buying.
> Power/weight numbers are **typical estimates**, not measured values for
> your exact parts; the maths is shown so you can redo it with real specs.

## Electronics

| # | Part | Qty | Why / spec to check | ~₹ (estimate) |
|---|---|---|---|---|
| 1 | VL53L0X ToF breakout | 3 | Breakout with on-board 2.8 V regulator (VIN 2.6–5.5 V). Range ≥1.2 m covers the 100 cm band with margin. | 300–500 ea |
| 2 | ESP32 DevKit V1 (30/38-pin) | 1 | Main brain; must match firmware pin chart. | 350–550 |
| 3 | ESP32-CAM (AI Thinker) | 1 | Camera board; ESP-NOW sender. | 450–700 |
| 4 | OV2640 camera head **with 75 mm 24-pin 0.5 mm FPC** | 1 | Ribbon length/pitch must match the CAM socket; 75 mm per design. Some kits ship short ribbons — check before buying. | 250–450 |
| 5 | PCM5102 (or PCM5100) DAC module | 1 | I2S line-out for voice clips. | 150–300 |
| 6 | Mini stereo/mono amp (PAM8403-class, ≤3 W) | 1 | Drives the frame speaker; keep gain low. | 60–150 |
| 7 | Small speaker 8 Ω 1–2 W **or** bone-conduction transducer | 1 | Bone conduction keeps ears open to traffic — preferred for a mobility aid if budget allows. | 100–900 |
| 8 | Tactile button 6×6 mm | 1 | Reflex trigger on toolbox lid. | 5–15 |
| 9 | Power bank, see sizing table below | 1 | Must output 5 V/2 A honestly (cheap banks lie). | 600–1500 |
| 10 | Braided USB-A → USB-C cable, ≥24 AWG, ~1 m | 1 | Bank → toolbox; braided survives pocket flexing. | 150–300 |
| 11 | Electrolytic caps: 1000 µF ≥6.3 V, 470 µF ≥6.3 V | 1+1 | Entry bulk cap + ESP32-CAM brown-out cap. | 20–40 |
| 12 | 2.2–4.7 kΩ resistors, only if the bus has no SDA/SCL pull-ups | 2 | One optional I²C pull-up pair to 3V3. The module pull-ups are on XSHUT and GPIO1, **not SDA/SCL**; do not fit XSHUT pulldowns. | 5 |
| 13 | 28 AWG silicone wire, assorted | ~3 m | Frame-flex tolerant wiring. | 100–200 |
| 14 | M2 heat-set inserts + M2 screws | 8+8 | Toolbox lid, sensor pods, CAM clamp. | 100–200 |

## 3D printing & mechanical

| # | Part | Qty | Notes | ~₹ (estimate) |
|---|---|---|---|---|
| 15 | PETG filament | ~80–120 g | Frame front + toolbox; PETG for heat resistance (face/sun). | prorated |
| 16 | TPU filament (optional) | ~10 g | Nose pads / temple tips for grip and comfort. | prorated |
| 17 | 75 mm FPC strain-relief clips (printed) | 3 | See print doc. | — |

Raspberry Pi, buck converter etc. from the cane build are **not** on the
glasses: the Pi stays home as the optional vision gateway. On-glasses tier is
fully offline for the reflex.

## Power budget (typical estimates @5 V)

| Load | Typical | Peak bursts |
|---|---|---|
| ESP32 DevKit, Wi-Fi on, `setSleep(false)` | ~160 mA | ~350 mA (TX) |
| ESP32-CAM streaming OV2640 | ~180 mA | ~310 mA |
| 3× VL53L0X (on 3V3 pin, shown at 5 V equivalent) | ~45 mA | ~60 mA |
| DAC + amp idle / speaking | ~20 / ~150 mA | ~400 mA (loud clip) |
| **Total** | **~0.40–0.45 A** | **~0.9–1.0 A** |

Bank runtime maths (honest version): usable 5 V capacity ≈ rated mAh × 3.7/5
× 0.85 efficiency ≈ rated mAh × 0.63.

| Bank (rated) | Usable @5 V | Runtime at 0.45 A continuous |
|---|---|---|
| 3 000 mAh (lipstick) | ~1 900 mAh | ~4 h |
| 5 000 mAh (pocket) | ~3 150 mAh | ~7 h |
| 10 000 mAh | ~6 300 mAh | ~14 h |

The design render's "**4–5 hours**" label matches a **3 000–3 500 mAh pocket
bank under continuous camera + Wi-Fi use**, or a 5 000 mAh bank with heavy
speech duty. For exhibition days pick 5 000–10 000 mAh and carry a spare;
the reflex tier keeps working while you swap banks only if you power-cycle
cleanly (sensors re-init at boot — that's fine, ~1 s).

Peak-check: 1.0 A burst must not sag 5 V below ~4.5 V at the CAM or it
brown-outs → that is what the 1000 µF entry cap + 470 µF CAM cap are for.

## Weight budget (estimates — weigh your real parts)

| Item | ~g |
|---|---|
| Printed frame front + pods | 12–18 |
| 3× VL53L0X breakout + wire | 6–9 |
| OV2640 head + ribbon | 4–6 |
| Toolbox printed shell | 15–22 |
| ESP32 DevKit + ESP32-CAM + DAC + amp | 35–45 |
| Button, caps, wire, inserts | 8–12 |
| **On-head total** | **~80–110 g** |

Honest note: ~100 g on the face is noticeable (regular glasses ≈ 25 g).
Mitigations if it bothers the wearer: move the toolbox from the temple to a
neck pendant or belt clip (the 75 mm ribbon then becomes a temple-to-neck
run — re-measure), or split the bank+amp off-head first (already off-head).
The render's temple toolbox is the starting point, not a law.
