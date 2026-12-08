# BlindSight Glasses — V2 mechanical spec: clean frame, hidden wires, 60–80 g

> Goal from the builders: "Ray-Ban clean", every wire inside the frame except
> the OV ribbon (which is thick), on-head weight 60–80 g. 100 g is rejected.
> This doc is the print/assembly target for rev-2. V1 numbers live in
> GLASSES_V1_PRINT_AND_ASSEMBLY.md; where the two disagree, V2 wins.

## The one honest physics rule

Electronics weigh what they weigh. The only way to a 60–80 g FACE is to move
mass off the face. So V2 splits the system in two:

| Zone | What lives there | Target mass |
|---|---|---|
| ON HEAD (frame) | 3× VL53L0X pods, OV2640 head + ribbon, I2C/power micro-wiring, hinge connectors | **38–52 g** |
| ON NECK (pendant, behind nape — like bone-conduction headphones) | ESP32 DevKit, ESP32-CAM, PCM5102 + amp, button, caps, buck/LDO | 65–85 g (neck, not face) |
| IN POCKET | power bank + braided USB-C | (already off-body) |

If you insist on the temple toolbox (V1 look), the honest on-head number is
85–110 g — over budget. The pendant is what makes 60–80 g real. Both remain
buildable; the firmware is identical for either.

## On-head budget (estimates — weigh your parts)

| Item | g |
|---|---|
| PETG frame front + temples, hollow-shell (1.2 mm walls, 15 % gyroid) | 14–18 |
| 3× VL53L0X breakout, headerless (solder wire direct, no pins) | 4.5–6 |
| OV2640 head + 75 mm FPC | 4–6 |
| 28–30 AWG micro-wire run (I2C + 3V3 + GND + 3× XSHUT), inside channels | 3–5 |
| Hinge micro-connectors (2× 8-pin FPC-to-board, frame ↔ pendant cable) | 2–3 |
| TPU nose pads + temple tips | 3–4 |
| **On-head total** | **31–42 g** (+ lenses if you glaze: +4–6 g) |

That lands inside 60–80 g even WITH lenses and a margin for glue.

## Ray-Ban-clean front: how the sensors hide

- Sensor pods sit BEHIND a dark gloss bezel strip (printed gloss-black PLA/PETG
  or smoked PC sheet 0.5 mm) that reads as a design line across the front.
- **Apertures stay open**: 5 × 5 mm windows per sensor, no cover glass (ToF +
  cover glass = phantom readings). A dark bezel around an open window looks
  like a sunglass accent from 1 m away; that is the trick.
- Pod aim is built into the seats: left −15°, centre 0°, right +15°.
- Camera head sits in the bridge block, lens flush with the bezel line;
  the bridge block doubles as the ribbon's first strain-relief anchor.

## Wire routing: everything inside except the OV ribbon

- Frame front is printed as TWO shells (outer + inner channel plate) that
  glue/snap together, trapping a 4 × 3 mm channel along the brow:
  `left pod → centre pod → right pod → right temple`.
- Right temple is a hollow tube (internal 6 × 4 mm) carrying the sensor bundle
  down to the hinge; print temples with a removable inner lid strip (snap fit)
  so wiring stays serviceable.
- At the hinge: bundle terminates in an 8-pin FPC-to-board connector; the
  pendant cable (thin, 4-conductor + shield, ~70 cm) continues from there.
  One connector = one service point = no soldering at the face.
- **OV ribbon**: 75 mm FPC runs bridge → right brow channel entry in its own
  5 mm channel, then exits at the hinge next to the sensor connector. If you
  must expose it, expose only the hinge-to-pendant segment and sleeve it in
  braided sleeving so it reads as a design element, not a loose wire.
- Bend rules unchanged from V1: min bend radius 8 mm, no 90° folds, strain
  relief clip every ~25 mm inside channels.

## Pendant (neck unit)

- Printed clamshell, internal 72 × 36 × 24 mm (same as V1 toolbox), worn at
  the nape on a soft cord or a magnetic breakaway lanyard (safety: it must
  release if snagged).
- Contents: ESP32 DevKit + ESP32-CAM stacked on 8 mm standoffs, PCM5102 +
  mini amp, tactile button on the shell edge (thumb-reach behind ear),
  1000 µF entry cap, 470 µF CAM cap.
- Audio out: 3.5 mm or JST to either (a) open-ear bone-conduction earpieces
  — preferred, ears stay open to traffic — or (b) a small pendant speaker.
- Vents both sides; USB-C entry at the bottom edge with printed grommet.

## Print settings (V2)

- Frame shells: PETG, 0.16 mm layers, 4 perimeters, 15 % gyroid, walls 1.2 mm;
  print front bezel-down on a brim, channels up, NO supports in channels.
- Temple tubes: PETG, printed vertically lid-side out; heat-set nothing in
  tubes (snap lids only — metal adds grams).
- Pendant clamshell: PETG 1.6 mm walls, M2 heat-set ×4, slide lid.
- Bezel strip: gloss black PLA or smoked PC sheet, 0.5–0.8 mm, CA-glued.
- TPU 95A: nose pads, temple tips, hinge boots.

## Assembly order (V2)

1. Print + deburr; dry-fit pods, camera head, hinge connectors.
2. Solder sensor pigtails (28 AWG). The module pull-ups are on XSHUT and
   GPIO1; do not fit external XSHUT pulldowns. GPIO1 stays unconnected unless
   interrupt firmware is added.
3. Lay the bundle in the brow channel L→C→R; close the channel plate;
   CA at 3 points only (serviceable).
4. Camera head + ribbon into bridge channel; clip strain reliefs.
5. Terminate hinge connector; continuity-test every line BEFORE gluing shells.
6. Pendant: stack boards, wire per GLASSES_V1_PIN_CHART.md (pins unchanged),
   button, caps, audio out.
7. Bench checklist from GLASSES_V1_PRINT_AND_ASSEMBLY.md, then wear-test:
   10 minutes, note pressure points; target "forgettable in 10 min".

## Honesty notes

- Hollow shells + micro-wire save ~10–14 g vs V1 solid prints; the big win is
  the pendant (~45 g off the face), not print tricks.
- Bone-conduction earpieces add ~25 g at the ears — count them if you use
  them; the 60–80 g budget above is frame-only.
- Weigh the finished frame on a kitchen scale and write the real number on
  the exhibition poster. An honest 74 g beats a claimed 60 g.
