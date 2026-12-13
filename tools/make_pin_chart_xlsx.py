#!/usr/bin/env python3
"""Write docs/hardware/Blindsight_Pin_Connection_Chart.xlsx from the firmware.

WHY THIS IS GENERATED AND NOT HAND-WRITTEN

An xlsx of exactly this name already sat in docs/hardware/ and it documented a
build that no longer exists: three HC-SR04 ultrasonic sensors on the 5 V bus,
with GPIO 13/14/27 wired as TRIG outputs and three ECHO lines running through
soldered voltage dividers into GPIO 34/35/39. The firmware drives three VL53L0X
laser time-of-flight sensors instead. Those same three pins are now XSHUT_L/C/R,
the dividers must not be built, and the sheet never mentioned SDA 21 or SCL 23 -
the I2C bus every reading arrives on.

Nothing caught it. No tool referenced the file and no document linked to it, so
it drifted beside three CI-pinned charts that all agreed with each other and
disagreed with it. It was also the most persuasive artefact in the folder,
because it opens in Excel and looks like a build sheet.

So the pin numbers here are read out of the sketches and out of the v3 diagram's
machine-readable table (which tools/check_hardware_docs.py already pins to the
firmware) on every run. A hand-written chart will drift again; this one cannot
say a pin the firmware does not define.

The workbook is OOXML written with the standard library only - xlsx is a zip of
XML parts, and CI installs nothing beyond flask and reportlab, so pulling in
openpyxl to write a spreadsheet would have added a dependency to a job that has
no business having one. check_hardware_docs.py reads it back the same way and
compares content against the firmware.

    python3 tools/make_pin_chart_xlsx.py [--out PATH]
"""

from __future__ import annotations

import argparse
import html
import io
import re
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET
from xml.sax.saxutils import escape

from check_hardware_docs import (
    PIN_CHART,
    PIN_SYMBOLS,
    firmware_defines,
    read_workbook,
)

REPO_ROOT = Path(__file__).resolve().parent.parent
GLASSES = REPO_ROOT / "firmware" / "esp32_glasses" / "BlindSight_Glasses.ino"
CAMERA = REPO_ROOT / "firmware" / "esp32_cam" / "BlindSight_Camera.ino"
DIAGRAM = REPO_ROOT / "docs/hardware/BlindSight_Glasses_Circuit_v3.html"
DEFAULT_OUT = REPO_ROOT / "docs/hardware/Blindsight_Pin_Connection_Chart.xlsx"

# Every part is written with this timestamp so two runs over unchanged inputs
# produce byte-identical files. Not strictly required - the CI check compares
# parsed content, not hashes - but a build artefact that changes for no reason
# makes every diff noise.
FIXED_DATE = (2026, 1, 1, 0, 0, 0)

BOLD = 1
TITLE = 2


# --------------------------------------------------------------------------
# reading the sources of truth
# --------------------------------------------------------------------------
def diagram_pin_rows(source: str) -> dict[str, dict[str, str]]:
    """Read the v3 diagram's pin table into {symbol: {role, value, connects}}.

    The diagram is the one place that explains what each pin is FOR; the firmware
    only says what it is. Both are read, and the firmware value always wins, so a
    stale explanation cannot smuggle in a stale pin number.
    """
    match = re.search(r'<table id="pin-table">(.*?)</table>', source, re.DOTALL)
    if not match:
        return {}
    rows: dict[str, dict[str, str]] = {}
    for row in re.findall(r"<tr>(.*?)</tr>", match.group(1), re.DOTALL):
        cells = [html.unescape(re.sub(r"<[^>]+>", "", c)).strip()
                 for c in re.findall(r"<td>(.*?)</td>", row, re.DOTALL)]
        if len(cells) >= 4:
            rows[cells[1]] = {"role": cells[0], "value": cells[2],
                              "connects": cells[3]}
    return rows


def load() -> tuple[dict[str, str], dict[str, str], dict[str, dict[str, str]]]:
    """Return (glasses pins, camera pins, diagram rows) or raise with the reason."""
    for path in (GLASSES, CAMERA, DIAGRAM, PIN_CHART):
        if not path.is_file():
            raise SystemExit(f"missing source of truth: {path}")
    glasses = firmware_defines(GLASSES.read_text(encoding="utf-8"))
    camera = firmware_defines(CAMERA.read_text(encoding="utf-8"))
    rows = diagram_pin_rows(DIAGRAM.read_text(encoding="utf-8"))

    needed = list(PIN_SYMBOLS) + [
        "TOF_BUDGET_US", "CLIP_SAMPLE_RATE",
        "I2C_INIT_CLOCK_HZ", "I2C_RUN_CLOCK_HZ",
    ]
    absent = [name for name in needed if name not in glasses]
    if absent:
        raise SystemExit(
            f"firmware no longer defines {', '.join(absent)}; this generator "
            "reads the sketches rather than repeating pin numbers, so it cannot "
            "guess a replacement")
    if not rows:
        raise SystemExit('the v3 diagram has no <table id="pin-table">')
    return glasses, camera, rows


def pin(glasses: dict[str, str], name: str) -> str:
    """A pin value from the firmware, verified non-empty by load()."""
    return glasses[name]


# --------------------------------------------------------------------------
# the workbook content
# --------------------------------------------------------------------------
def sheet_read_this_first(glasses: dict[str, str]) -> list[list[object]]:
    sda, scl = pin(glasses, "I2C_SDA"), pin(glasses, "I2C_SCL")
    init_khz = str(int(pin(glasses, "I2C_INIT_CLOCK_HZ")) // 1000)
    run_khz = str(int(pin(glasses, "I2C_RUN_CLOCK_HZ")) // 1000)
    return [
        ["BlindSight glasses - pin connection chart (v3)", "", "", ""],
        [("Generated by tools/make_pin_chart_xlsx.py from the firmware. "
         "Do not hand-edit: the next run overwrites it."), "", "", ""],
        ["", "", "", ""],
        [("IF YOU HAVE AN OLDER PRINTED OR EXCEL VERSION OF THIS CHART, THROW IT "
         "AWAY"), "", "", ""],
        ["", "", "", ""],
        ["Item", "Old chart (v2)", "This chart (v3)", "Why it changed"],
        ["Distance sensors", "3 x HC-SR04 ultrasonic",
         "3 x VL53L0X laser time-of-flight",
         ("ultrasound spreads and misses thin obstacles; the laser reads a narrow "
         "cone, which is what a cane replacement needs")],
        ["GPIO 13 / 14 / 27", "HC-SR04 TRIG outputs",
         (f"XSHUT_L {pin(glasses, 'XSHUT_L')} / XSHUT_C "
         f"{pin(glasses, 'XSHUT_C')} / XSHUT_R {pin(glasses, 'XSHUT_R')}"),
         ("same three pins, completely different job: they are now I2C shutdown "
         "lines used to give three identical sensors three addresses")],
        ["ECHO voltage dividers", "build 3, into GPIO 34 / 35 / 39",
         "DO NOT BUILD - there are no ECHO pins",
         ("an HC-SR04 echoes at 5 V so it needed a divider; a VL53L0X talks I2C "
         "at 3.3 V and has no echo line at all")],
        ["Sensor supply", "5 V BUS", "3V3 only",
         ("VL53L0X VDD is 2.6-3.5 V. A bare module on the 5 V rail can be "
         "destroyed; a carrier with an onboard regulator survives, but nothing "
         "here needs 5 V")],
        ["I2C bus", "not mentioned at all", f"SDA {sda}, SCL {scl}",
         (f"every reading arrives on these wires. XSHUT/GPIO1 onboard pull-ups "
         f"do not bias SDA/SCL; verify the separate I2C pull-ups. Address "
         f"assignment uses {init_khz} kHz; ranging tries {run_khz} kHz with "
         f"{init_khz} kHz fallback")],
        ["Ranging rate", "triggered per sensor",
         (f"{pin(glasses, 'TOF_BUDGET_US')} us budget "
         f"(about {round(1_000_000 / int(pin(glasses, 'TOF_BUDGET_US')))} "
         "readings/s per sensor)"),
         "the sensors are read continuously, not pulsed"],
        ["", "", "", ""],
        ["HONEST STATUS OF THIS HARDWARE", "", "", ""],
        [("The glasses are designed, documented and compiled in CI, but they have "
         "never been assembled. The reflex tier that was demonstrated ran on the "
         "HC-SR04 cane board. See docs/PROJECT_REPORT.md and the banner on the "
         "v3 circuit diagram."), "", "", ""],
        ["", "", "", ""],
        ["Three audio paths exist and only one is a safety path:", "", "", ""],
        [("1. Glasses speaker (PCM5102) - the safety reflex. Works with no phone "
         "and no network."), "", "", ""],
        ["2. Phone earbuds over BLE - richer guidance.", "", "", ""],
        ["3. Phone speaker via the web app - no Bluetooth in a browser.", "", "", ""],
        ["", "", "", ""],
        ["Flashing order", "esp32_main first, then esp32_cam", "", ""],
        [("The camera sketch pairs over ESP-NOW by MAC address. Put the MAIN "
         "board's MAC into BLINDSIGHT_MAIN_ESP_MAC before flashing the camera; "
         "the placeholder in the sketch will not pair with anything."), "", "", ""],
    ]


def sheet_main_esp32(glasses: dict[str, str],
                     rows: dict[str, dict[str, str]]) -> list[list[object]]:
    out: list[list[object]] = [
        ["Main ESP32 DevKit V1 - complete pin list"],
        [("Every GPIO below is read from firmware/esp32_glasses/"
         "BlindSight_Glasses.ino at generation time.")],
        [],
        ["ESP32 pin", "Firmware symbol", "Role", "Connects to"],
        ["VIN (5V)", "-", "Power in",
         "5 V bus from the buck converter. Never put 5 V on a GPIO."],
        ["GND", "-", "Ground", "common GND bus - every board shares it"],
        ["3V3", "-", "Power out",
         ("supplies the three VL53L0X (about 60 mA together). Do not take 5 V "
         "from this pin for the camera.")],
    ]
    order = ("I2C_SDA", "I2C_SCL", "XSHUT_L", "XSHUT_C", "XSHUT_R",
             "BUTTON", "I2S_BCK", "I2S_WS", "I2S_DIN")
    for name in order:
        info = rows.get(name, {})
        out.append([f"GPIO {glasses[name]}", name,
                    info.get("role", ""), info.get("connects", "")])
    out.append([])
    out.append([("Not used by the glasses firmware: GPIO 34, 35, 36, 39. These "
                "are input-only pins and the old chart wired HC-SR04 ECHO lines "
                "into three of them. Leave them unconnected.")])
    out.append([("ADDR_L / ADDR_C / ADDR_R "
                f"({glasses['ADDR_L']}, {glasses['ADDR_C']}, "
                f"{glasses['ADDR_R']}) are I2C addresses assigned in software at "
                "boot, not pins. They appear on the sensor sheet.")])
    return out


def sheet_sensors(glasses: dict[str, str]) -> list[list[object]]:
    sda, scl = pin(glasses, "I2C_SDA"), pin(glasses, "I2C_SCL")
    init_khz = str(int(pin(glasses, "I2C_INIT_CLOCK_HZ")) // 1000)
    run_khz = str(int(pin(glasses, "I2C_RUN_CLOCK_HZ")) // 1000)
    out: list[list[object]] = [
        ["Three VL53L0X laser time-of-flight sensors on one I2C bus"],
        [("All three are the same part and all three power up at address 0x29. "
         "They are told apart by holding two of them in reset with XSHUT while "
         "the third is re-addressed, one at a time.")],
        [],
        ["Sensor", "Aim", "VCC", "GND", "SDA", "SCL", "XSHUT from GPIO",
         "Module XSHUT/GPIO1 pull-ups", "Address assigned at boot"],
        ["LEFT", "about 45 deg left", "3V3", "GND bus", f"GPIO {sda}",
         f"GPIO {scl}", f"GPIO {pin(glasses, 'XSHUT_L')}",
         "onboard (no external pulldown)", pin(glasses, "ADDR_L")],
        ["CENTRE", "straight ahead", "3V3", "GND bus", f"GPIO {sda}",
         f"GPIO {scl}", f"GPIO {pin(glasses, 'XSHUT_C')}",
         "onboard (no external pulldown)", pin(glasses, "ADDR_C")],
        ["RIGHT", "about 45 deg right", "3V3", "GND bus", f"GPIO {sda}",
         f"GPIO {scl}", f"GPIO {pin(glasses, 'XSHUT_R')}",
         "onboard (no external pulldown)", pin(glasses, "ADDR_R")],
        [],
        ["The onboard pull-ups are on XSHUT and GPIO1, NOT SDA/SCL."],
        [("The ESP32 drives XSHUT directly. Do not fit external XSHUT pulldowns: "
         "they contend with the onboard pull-up while the ESP32 pin is "
         "high-impedance during reset, leaving XSHUT at an undefined level. "
         "GPIO1 is not used by this firmware and stays unconnected.")],
        [("SDA and SCL still need separate pull-ups to 3V3. Check whether the "
         "breakouts or another device on the bus supplies them; if none are "
         "present, fit one suitable pair near the ESP32 (typically 2.2-4.7 kOhm "
         "for short 3.3 V wiring).")],
        [(f"Firmware: all XSHUT lines are driven low before I2C starts. Address "
         f"assignment runs at {init_khz} kHz; a failed sensor is returned to "
         f"shutdown so it cannot collide at 0x29. Normal ranging tries {run_khz} "
         f"kHz and falls back to {init_khz} kHz if a sensor stops ACKing.")],
        [],
        ["Wiring notes"],
        [("Keep sensor cables short and away from the I2S audio wires. SDA and SCL "
         "run next to BCK/WS/DIN, and crosstalk shows up as clicks in the audio.")],
        [("Use 4-core cable per sensor: 3V3, GND, SDA, SCL - plus XSHUT, so five "
         "conductors. SDA and SCL are shared, so run them as one bus with a stub "
         "to each sensor rather than daisy-chaining fresh pairs.")],
        [("The VL53L0X is rated to about 2 m and manages about 1.2 m indoors "
         "against typical surfaces. That is shorter than an HC-SR04's 4 m, and "
         "it is the reason the reflex bands are set where they are.")],
        [],
        ["Reflex bands the firmware uses (millimetres)"],
        ["under 25", "stop"],
        ["25 to 45", "steer around it"],
        ["45 to 100", "proceed carefully"],
        ["100 and over", "path clear"],
        [],
        [("Clip semantics - a clip names the direction to MOVE to, never the side "
         "the hazard is on")],
        ["Hazard near the left sensor", ("play right.wav - 'Obstacle ahead. Move "
         "right.'")],
        ["Hazard near the right sensor", "play left.wav"],
        ["Hazard dead ahead and close", "play stop.wav"],
        ["Nothing in range", "play clear.wav"],
    ]
    return out


def sheet_dac(glasses: dict[str, str]) -> list[list[object]]:
    return [
        ["PCM5102 / PCM5100 I2S DAC - the safety speaker"],
        [("This is the primary audio path. It speaks with no phone, no network "
         "and no Pi in sight.")],
        [],
        ["DAC pin", "Connects to", "Notes"],
        ["VIN / VCC", "5 V bus",
         "check your module accepts 5 V; some bare boards want 3V3"],
        ["GND", "GND bus", "common ground with the ESP32"],
        ["BCK", f"ESP32 GPIO {pin(glasses, 'I2S_BCK')}", "bit clock"],
        ["LCK / LRCK / WS", f"ESP32 GPIO {pin(glasses, 'I2S_WS')}",
         "word select"],
        ["DIN", f"ESP32 GPIO {pin(glasses, 'I2S_DIN')}", "data out"],
        ["SCK", "GND, or leave open",
         "if there is no sound or only hiss, tie it to GND"],
        ["XSMT", "3V3 if the pin is broken out",
         "must be HIGH to unmute; many modules strap it already"],
        [],
        ["Sample rate", f"{pin(glasses, 'CLIP_SAMPLE_RATE')} Hz",
         "the shipped clips are 22050 Hz mono 16-bit"],
        [],
        [("Clips live in firmware/esp32_glasses/data/, which is EMPTY in the "
         "repository. Generate them and copy them across with sync_clips.sh, or "
         "the glasses will boot silent.")],
    ]


def sheet_camera(camera: dict[str, str]) -> list[list[object]]:
    out: list[list[object]] = [
        ["ESP32-CAM (AI-Thinker) with OV2640"],
        [("Flashed SECOND, after the main board, because it pairs over ESP-NOW "
         "using the main board's MAC address.")],
        [],
        ["Before flashing", ("Set BLINDSIGHT_MAIN_ESP_MAC in the camera sketch to "
         "the MAC of the main ESP32. The committed value is a placeholder "
         "(AA:BB:CC:DD:EE:FF) and will not pair with anything.")],
        [],
        ["Mode", "CAM pin", "Connects to", "Notes"],
        ["RUN", "5V", "5 V bus from the buck",
         "not from the ESP32's 3V3 pin - the camera browns out"],
        ["RUN", "GND", "GND bus", ""],
        ["RUN", "5V and GND", "470-1000 uF, at least 6.3 V, across them",
         ("long leg to 5 V, striped leg to GND. Capture current spikes; without "
         "this the board resets mid-photo")],
        ["RUN", "GPIO 0", "NOTHING - leave floating",
         ("if it is grounded at power-up the board enters flash mode instead of "
         "running")],
        ["RUN", "U0R / U0T", "nothing", "serial is not used while running"],
        ["FLASH", "U0R (GPIO3)", "USB-TTL TXD",
         "CROSSED. This is the most common wiring mistake on this board."],
        ["FLASH", "U0T (GPIO1)", "USB-TTL RXD", "CROSSED"],
        ["FLASH", "GPIO 0", "GND while power is applied",
         "then remove the link and reset to run"],
        ["FLASH", "GND", "USB-TTL GND", "never connect TTL 5V to the CAM"],
        [],
        ["OV2640 pin map the camera firmware uses"],
    ]
    order = ("PWDN_GPIO_NUM", "RESET_GPIO_NUM", "XCLK_GPIO_NUM", "SIOD_GPIO_NUM",
             "SIOC_GPIO_NUM", "Y9_GPIO_NUM", "Y8_GPIO_NUM", "Y7_GPIO_NUM",
             "Y6_GPIO_NUM", "Y5_GPIO_NUM", "Y4_GPIO_NUM", "Y3_GPIO_NUM",
             "Y2_GPIO_NUM", "VSYNC_GPIO_NUM", "HREF_GPIO_NUM", "PCLK_GPIO_NUM")
    for name in order:
        if name in camera:
            out.append(["", name.replace("_GPIO_NUM", ""), camera[name], ""])
    out.append([])
    out.append([("These numbers are fixed by the AI-Thinker board layout, not "
                "chosen by us. They are listed so a reader can see they are "
                "accounted for, and so a wrong camera sketch fails CI.")])
    out.append([(f"Cadence: one photo every "
                f"{camera.get('CAPTURE_EVERY_MS', '?')} ms while running.")])
    return out


def sheet_power(glasses: dict[str, str]) -> list[list[object]]:
    return [
        ["Power plan - one regulated 5 V rail"],
        [("12 V in, through a 3 A fuse, to a buck converter set to 5 V. The "
         "Raspberry Pi stays on its own power bank and shares only data, never "
         "a supply rail.")],
        [],
        ["Load", "Typical", "Peak", "On which supply"],
        ["Main ESP32 (Wi-Fi transmit)", "120 mA", "400 mA", "buck 5 V bus"],
        ["ESP32-CAM (capture plus Wi-Fi)", "250 mA", "800 mA", "buck 5 V bus"],
        ["PCM5102 DAC", "25 mA", "50 mA", "buck 5 V bus"],
        ["3 x VL53L0X", "60 mA together", "60 mA",
         "3V3 from the ESP32 - NOT the 5 V bus"],
        ["TOTAL on the buck", "about 0.4 A", "about 1.25 A",
         "a 3 A buck leaves roughly 2.4x headroom"],
        ["Raspberry Pi 3B+", "700 mA", "2500 mA",
         "OWN power bank - electrically isolated"],
        [],
        ["Wiring rules"],
        [("At least 24 AWG for the 5 V and GND bus runs; thinner wire drops "
         "volts under a Wi-Fi transmit spike and the ESP32 browns out.")],
        [("One star ground. Every GND returns to a single point on the bus. "
         "Daisy-chained grounds put audio return current through the sensor "
         "ground and you hear it.")],
        [("Sensors and PCM5102 on 3V3 draw about 60 mA between them, which the "
         "DevKit's onboard regulator handles. Do not add the camera to 3V3.")],
        ["5 V at 2 A minimum for the whole build."],
        [("Peak across the build is about 0.7 A on the glasses side; the buck is "
         "sized for the camera, which is the hungry one.")],
    ]


def sheet_checklist(glasses: dict[str, str]) -> list[list[object]]:
    sda, scl = pin(glasses, "I2C_SDA"), pin(glasses, "I2C_SCL")
    rows: list[list[object]] = [
        ["Build checklist - every connection, in the order to make them"],
        [("Tick a row only after you have measured it. A wrong I2C address is "
         "silent, and a shared ground that is not actually shared is silent too.")],
        [],
        ["#", "From", "To", "Type", "Done"],
    ]
    steps = [
        ("12 V source +", "Buck IN+ through a 3 A fuse", "Power"),
        ("12 V source -", "Buck IN-", "Power"),
        ("Buck OUT+", "5 V bus (lever nut)", "Power"),
        ("Buck OUT-", "GND bus (lever nut)", "Power"),
        ("5 V bus", "ESP32 VIN", "Power"),
        ("GND bus", "ESP32 GND", "Power"),
        ("5 V bus", "ESP32-CAM 5V", "Power"),
        ("GND bus", "ESP32-CAM GND", "Power"),
        ("470-1000 uF cap +", "ESP32-CAM 5V", "Power"),
        ("470-1000 uF cap -", "ESP32-CAM GND", "Power"),
        ("ESP32 3V3", "all three VL53L0X VCC", "Power"),
        ("GND bus", "all three VL53L0X GND", "Power"),
        (f"ESP32 GPIO {sda}", "all three VL53L0X SDA (shared bus)", "I2C"),
        (f"ESP32 GPIO {scl}", "all three VL53L0X SCL (shared bus)", "I2C"),
        (f"ESP32 GPIO {pin(glasses, 'XSHUT_L')}", "LEFT VL53L0X XSHUT", "I2C"),
        (f"ESP32 GPIO {pin(glasses, 'XSHUT_C')}", "CENTRE VL53L0X XSHUT", "I2C"),
        (f"ESP32 GPIO {pin(glasses, 'XSHUT_R')}", "RIGHT VL53L0X XSHUT", "I2C"),
        ("Meter check", "SDA and SCL each have a pull-up to 3V3", "I2C"),
        ("Do NOT fit", "external XSHUT pulldowns - they are onboard", "I2C"),
        (f"ESP32 GPIO {pin(glasses, 'I2S_BCK')}", "PCM5102 BCK", "I2S"),
        (f"ESP32 GPIO {pin(glasses, 'I2S_WS')}", "PCM5102 LCK / LRCK", "I2S"),
        (f"ESP32 GPIO {pin(glasses, 'I2S_DIN')}", "PCM5102 DIN", "I2S"),
        ("5 V bus", "PCM5102 VIN", "Power"),
        ("GND bus", "PCM5102 GND", "Power"),
        ("PCM5102 SCK", "GND (or leave open)", "Audio"),
        (f"ESP32 GPIO {pin(glasses, 'BUTTON')}",
         "tactile switch, other terminal to GND", "Input"),
        ("USB-TTL TXD", "ESP32-CAM U0R (crossed)", "Flashing"),
        ("USB-TTL RXD", "ESP32-CAM U0T (crossed)", "Flashing"),
        ("USB-TTL GND", "ESP32-CAM GND", "Flashing"),
        ("Raspberry Pi", "its own power bank - data only, no shared rail",
         "Isolation"),
    ]
    for index, (src, dst, kind) in enumerate(steps, 1):
        rows.append([index, src, dst, kind, ""])
    rows.append([])
    rows.append(["After wiring", ("power up and confirm the serial log reports "
                 "three sensors answering at "
                 f"{pin(glasses, 'ADDR_L')}, {pin(glasses, 'ADDR_C')} and "
                 f"{pin(glasses, 'ADDR_R')}. If a sensor is missing, read the "
                 "logged I2C error, check its XSHUT voltage during the wake "
                 "sequence and verify the separate SDA/SCL pull-ups; "
                 "XSHUT/GPIO1 pull-ups do not bias the I2C bus. A failed sensor "
                 "is held in shutdown so it cannot collide at 0x29.")])
    rows.append(["", ("Then confirm a clip plays. The data/ folder ships empty, "
                 "so silence usually means the clips were never copied, not that "
                 "the wiring is wrong.")])
    return rows


# --------------------------------------------------------------------------
# OOXML writing
# --------------------------------------------------------------------------
def _col_letter(index: int) -> str:
    """0-based column index to an Excel column name."""
    letters = ""
    index += 1
    while index:
        index, remainder = divmod(index - 1, 26)
        letters = chr(65 + remainder) + letters
    return letters


def _cell(ref: str, value: object, style: int) -> str:
    if value is None or value == "":
        return ""
    if isinstance(value, bool):
        value = "yes" if value else ""
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return f'<c r="{ref}" s="{style}"><v>{value}</v></c>'
    text = escape(str(value))
    return (f'<c r="{ref}" t="inlineStr" s="{style}">'
            f'<is><t xml:space="preserve">{text}</t></is></c>')


def sheet_xml(rows: list[list[object]], widths: list[int], freeze: int) -> str:
    """Render one worksheet. Row 1 is the title, and `freeze` rows are pinned."""
    used_cols = max((len(r) for r in rows if r), default=1)
    last_col = _col_letter(max(used_cols, len(widths)) - 1)
    parts = [
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>',
        ('<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/'
        '2006/main">'),
        f'<dimension ref="A1:{last_col}{max(len(rows), 1)}"/>',
        "<sheetViews><sheetView workbookViewId=\"0\">",
    ]
    if freeze > 0:
        parts.append(
            f'<pane ySplit="{freeze}" topLeftCell="A{freeze + 1}" '
            f'activePane="bottomLeft" state="frozen"/>'
            f'<selection pane="bottomLeft" activeCell="A{freeze + 1}" '
            f'sqref="A{freeze + 1}"/>')
    parts.append("</sheetView></sheetViews>")
    parts.append('<sheetFormatPr baseColWidth="9" defaultRowHeight="15"/>')
    if widths:
        parts.append("<cols>")
        for i, width in enumerate(widths):
            parts.append(f'<col min="{i + 1}" max="{i + 1}" width="{width}" '
                         'customWidth="1"/>')
        parts.append("</cols>")
    parts.append("<sheetData>")
    for r_index, row in enumerate(rows, 1):
        parts.append(f'<row r="{r_index}">')
        for c_index, value in enumerate(row):
            if r_index == 1:
                style = TITLE
            elif _is_header(row):
                style = BOLD
            else:
                style = 0
            cell = _cell(f"{_col_letter(c_index)}{r_index}", value, style)
            if cell:
                parts.append(cell)
        parts.append("</row>")
    parts.append("</sheetData></worksheet>")
    return "".join(parts)


def _is_header(row: list[object]) -> bool:
    """A row of short non-empty labels is a header row, and gets bold first cell."""
    filled = [c for c in row if c not in (None, "")]
    return bool(filled) and len(filled) >= 2 and all(
        isinstance(c, str) and len(c) < 34 for c in filled)


_STYLES = (
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
    '<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
    '<fonts count="3">'
    '<font><sz val="11"/><color theme="1"/><name val="Calibri"/></font>'
    '<font><b/><sz val="11"/><color theme="1"/><name val="Calibri"/></font>'
    '<font><b/><sz val="14"/><color theme="1"/><name val="Calibri"/></font>'
    "</fonts>"
    '<fills count="2"><fill><patternFill patternType="none"/></fill>'
    '<fill><patternFill patternType="gray125"/></fill></fills>'
    '<borders count="1"><border><left/><right/><top/><bottom/><diagonal/>'
    "</border></borders>"
    '<cellStyleXfs count="1">'
    '<xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>'
    '<cellXfs count="3">'
    '<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>'
    '<xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>'
    '<xf numFmtId="0" fontId="2" fillId="0" borderId="0" xfId="0" applyFont="1"/>'
    "</cellXfs>"
    '<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/>'
    "</cellStyles></styleSheet>"
)


def write_workbook(target, sheets: list[tuple[str, list[list[object]],
                                              list[int], int]]) -> None:
    """Write the sheets to an xlsx package.

    `sheets` is a list of (name, rows, widths, frozen_rows). `target` is a Path to
    create, or an open binary stream to write into - --check uses the second form
    so it can compare without touching the committed file.
    """
    main_ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    rel_ns = "http://schemas.openxmlformats.org/package/2006/relationships"
    doc_rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    content = ['<?xml version="1.0" encoding="UTF-8" standalone="yes"?>',
               ('<Types xmlns="http://schemas.openxmlformats.org/package/2006/'
               'content-types">'),
               ('<Default Extension="rels" ContentType="application/vnd.'
               'openxmlformats-package.relationships+xml"/>'),
               '<Default Extension="xml" ContentType="application/xml"/>',
               ('<Override PartName="/xl/workbook.xml" ContentType="application/'
               'vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'),
               ('<Override PartName="/xl/styles.xml" ContentType="application/vnd'
               '.openxmlformats-officedocument.spreadsheetml.styles+xml"/>'),
               # Excel refuses to open a package whose parts are not all declared
               # here - it offers to "repair" the file and drops content. core.xml
               # is written below, so it is declared too.
               ('<Override PartName="/docProps/core.xml" ContentType="application/'
               'vnd.openxmlformats-package.core-properties+xml"/>')]
    for i in range(len(sheets)):
        content.append(
            f'<Override PartName="/xl/worksheets/sheet{i + 1}.xml" '
            'ContentType="application/vnd.openxmlformats-officedocument.'
            'spreadsheetml.worksheet+xml"/>')
    content.append("</Types>")

    root_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        f'<Relationships xmlns="{rel_ns}">'
        f'<Relationship Id="rId1" Type="{doc_rel}/officeDocument" '
        'Target="xl/workbook.xml"/></Relationships>')

    workbook = ['<?xml version="1.0" encoding="UTF-8" standalone="yes"?>',
                f'<workbook xmlns="{main_ns}" xmlns:r="{doc_rel}"><sheets>']
    for i, (name, _, _, _) in enumerate(sheets):
        # Excel forbids : \ / ? * [ ] and caps names at 31 characters.
        safe = re.sub(r"[:\\/?*\[\]]", "-", name)[:31]
        workbook.append(f'<sheet name="{escape(safe)}" sheetId="{i + 1}" '
                        f'r:id="rId{i + 1}"/>')
    workbook.append("</sheets></workbook>")

    wb_rels = ['<?xml version="1.0" encoding="UTF-8" standalone="yes"?>',
               f'<Relationships xmlns="{rel_ns}">']
    for i in range(len(sheets)):
        wb_rels.append(f'<Relationship Id="rId{i + 1}" Type="{doc_rel}/worksheet" '
                       f'Target="worksheets/sheet{i + 1}.xml"/>')
    wb_rels.append(f'<Relationship Id="rId{len(sheets) + 1}" '
                   f'Type="{doc_rel}/styles" Target="styles.xml"/>')
    wb_rels.append("</Relationships>")

    core = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/'
        '2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/'
        '1.1/" xmlns:dcterms="http://purl.org/dc/terms/" '
        'xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">'
        "<dc:title>BlindSight pin connection chart</dc:title>"
        "<dc:creator>tools/make_pin_chart_xlsx.py</dc:creator>"
        "<cp:lastModifiedBy>tools/make_pin_chart_xlsx.py</cp:lastModifiedBy>"
        "<dcterms:created xsi:type=\"dcterms:W3CDTF\">2026-01-01T00:00:00Z"
        "</dcterms:created>"
        "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">2026-01-01T00:00:00Z"
        "</dcterms:modified></cp:coreProperties>")

    if isinstance(target, Path):
        target.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as bundle:
        def put(name: str, payload: str) -> None:
            info = zipfile.ZipInfo(name, date_time=FIXED_DATE)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            bundle.writestr(info, payload.encode("utf-8"))

        put("[Content_Types].xml", "".join(content))
        put("_rels/.rels", root_rels)
        put("docProps/core.xml", core)
        put("xl/workbook.xml", "".join(workbook))
        put("xl/_rels/workbook.xml.rels", "".join(wb_rels))
        put("xl/styles.xml", _STYLES)
        for i, (_, rows, widths, freeze) in enumerate(sheets):
            put(f"xl/worksheets/sheet{i + 1}.xml",
                sheet_xml(rows, widths, freeze))


def _diff(expected: list[tuple[str, list[list[str]]]],
          actual: list[tuple[str, list[list[str]]]]) -> list[str]:
    """Explain how a committed workbook differs from a freshly generated one.

    "Stale" is not an actionable message. Naming the sheet, the row and both
    values is, which is the difference between a check a contributor fixes and a
    check a contributor works around.
    """
    problems: list[str] = []
    expected_names = [name for name, _ in expected]
    actual_names = [name for name, _ in actual]
    if expected_names != actual_names:
        problems.append(f"sheets: expected {expected_names}, found {actual_names}")
    actual_by_name = dict(actual)
    for name, want_rows in expected:
        got_rows = actual_by_name.get(name)
        if got_rows is None:
            continue
        if len(want_rows) != len(got_rows):
            problems.append(f"'{name}': expected {len(want_rows)} rows, "
                            f"found {len(got_rows)}")
        for index, (want, got) in enumerate(zip(want_rows, got_rows), 1):
            if want != got:
                first = next((i for i in range(max(len(want), len(got)))
                              if (want[i:i + 1] or [""])[0]
                              != (got[i:i + 1] or [""])[0]), 0)
                letter = _col_letter(first)
                problems.append(
                    f"'{name}' {letter}{index}: firmware says "
                    f"{(want[first:first + 1] or [''])[0]!r}, workbook says "
                    f"{(got[first:first + 1] or [''])[0]!r}")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--out", default=str(DEFAULT_OUT),
                        help="where to write the workbook")
    parser.add_argument("--check", action="store_true",
                        help="verify the committed workbook already matches the "
                             "firmware, and do not write anything")
    args = parser.parse_args()

    glasses, camera, rows = load()
    sheets: list[tuple[str, list[list[object]], list[int], int]] = [
        ("Read this first", sheet_read_this_first(glasses), [26, 34, 40, 60], 0),
        ("Main ESP32 pins", sheet_main_esp32(glasses, rows), [16, 16, 24, 66], 4),
        ("VL53L0X sensors", sheet_sensors(glasses),
         [12, 20, 8, 10, 12, 12, 20, 16, 24], 4),
        ("DAC and audio", sheet_dac(glasses), [22, 34, 72], 4),
        ("ESP32-CAM", sheet_camera(camera), [12, 22, 44, 66], 5),
        ("Power plan", sheet_power(glasses), [34, 18, 16, 46], 4),
        ("Build checklist", sheet_checklist(glasses), [6, 34, 56, 12, 8], 4),
    ]

    out = Path(args.out)
    if args.check:
        # Reproduce in memory and compare against what is committed, so a stale
        # workbook fails CI instead of quietly disagreeing with the firmware the
        # way the HC-SR04 one did.
        if not out.is_file():
            print(f"[FAIL] {out} is missing")
            return 1
        buffer = io.BytesIO()
        write_workbook(buffer, sheets)
        # Compare parsed CONTENT, never bytes. A zip's compressed output depends
        # on the zlib build, so byte equality would fail on a CI runner that
        # happens to compress differently - a spurious failure teaches people to
        # ignore the check, which is worse than not having it.
        expected = read_workbook(buffer.getvalue())
        try:
            actual = read_workbook(out)
        except (zipfile.BadZipFile, ET.ParseError, KeyError, IndexError) as exc:
            print(f"[FAIL] {out} is not a readable workbook: {exc!r}")
            return 1
        problems = _diff(expected, actual)
        if problems:
            print(f"[FAIL] {out} does not match the firmware:")
            for line in problems[:12]:
                print(f"  {line}")
            if len(problems) > 12:
                print(f"  ... and {len(problems) - 12} more")
            print("regenerate it with: python3 tools/make_pin_chart_xlsx.py")
            return 1
        print(f"pin chart workbook is current ({len(expected)} sheets)")
        return 0

    write_workbook(out, sheets)
    total = sum(len(r) for _, r, _, _ in sheets)
    print(f"wrote {out} ({len(sheets)} sheets, {total} rows)")
    return 0



if __name__ == "__main__":
    raise SystemExit(main())
