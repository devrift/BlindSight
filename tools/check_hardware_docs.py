#!/usr/bin/env python3
"""Keep the hardware documents tied to the firmware they describe.

A wiring diagram is the one artefact in this repository that a person builds from
without ever running the code, and the glasses it describes have never been
assembled. So a wrong pin here is not a cosmetic drift that a test run would
catch later: it is the instruction that gets soldered. The earlier cane diagram
had no such gate, which is why nothing noticed it documented a board the project
no longer ships.

Every check below reads a value out of the firmware or out of
tools/verify_wav.py's EXPECTED_TEXT and then looks for the same value in the
documents. Nothing here holds a hardcoded pin number, so moving a pin in the
sketch and not in the diagram fails the build - in both directions, since a
diagram row naming a symbol the firmware has stopped defining fails too.

The gate also pins the hardware sequence, not just the pin map: the glasses
firmware must hold every XSHUT low before I2C starts, isolate failed sensors
so they cannot collide at 0x29, verify assigned addresses, and use the
100 kHz boot / 400 kHz run / 100 kHz fallback clock contract. The public
hardware page, firmware guides and generated Excel chart must all describe
that same behaviour. A documentation-only correction cannot leave the code
behind again.

Usage: python tools/check_hardware_docs.py
Exit 0 when every document agrees with the code, 1 otherwise.
"""

from __future__ import annotations

import collections
import re
import subprocess
import sys
import zipfile
from html.parser import HTMLParser
from pathlib import Path
from xml.etree import ElementTree

from verify_wav import EXPECTED_TEXT

REPO_ROOT = Path(__file__).resolve().parent.parent

DIAGRAM = REPO_ROOT / "docs/hardware/BlindSight_Glasses_Circuit_v3.html"
PIN_CHART = REPO_ROOT / "docs/hardware/GLASSES_V1_PIN_CHART.md"
PIN_XLSX = REPO_ROOT / "docs/hardware/Blindsight_Pin_Connection_Chart.xlsx"
PIN_XLSX_GENERATOR = REPO_ROOT / "tools/make_pin_chart_xlsx.py"
GLASSES_INO = REPO_ROOT / "firmware/esp32_glasses/BlindSight_Glasses.ino"
CAM_INO = REPO_ROOT / "firmware/esp32_cam/BlindSight_Camera.ino"
CANE_DIAGRAM = REPO_ROOT / "docs/hardware/Blindsight_Wiring_Diagram_v2.html"
INDEX_HTML = REPO_ROOT / "index.html"
TECHNICAL_HTML = REPO_ROOT / "technical.html"
QUICKSTART = REPO_ROOT / "QUICKSTART.md"
README = REPO_ROOT / "README.md"
SOFTWARE_MAP = REPO_ROOT / "docs/hardware/GLASSES_SOFTWARE_MAP.md"
PROJECT_REPORT = REPO_ROOT / "docs/PROJECT_REPORT.md"
SEARCH_INDEX = REPO_ROOT / "public/assets/js/main.js"
FIRMWARE_VARIANTS = REPO_ROOT / "firmware/FIRMWARE_VARIANTS.md"
GLASSES_README = REPO_ROOT / "firmware/esp32_glasses/README.md"

# Pins a builder solders. Every one must appear in the diagram's pin table with
# the value the firmware defines it as.
PIN_SYMBOLS = (
    "I2C_SDA", "I2C_SCL", "XSHUT_L", "XSHUT_C", "XSHUT_R",
    "ADDR_L", "ADDR_C", "ADDR_R", "BUTTON", "I2S_BCK", "I2S_WS", "I2S_DIN",
)

# Timing and framing constants the diagram quotes to a reader. Checked the same
# way, because a wrong timeout in print is as misleading as a wrong pin.
CONSTANTS = (
    "TOF_BUDGET_US", "TOF_TIMEOUT_MS", "WIFI_CONNECT_TIMEOUT_MS",
    "SERVER_PROBE_TIMEOUT_MS", "HTTP_TIMEOUT_MS", "FRAME_STALL_TIMEOUT_MS",
    "WIFI_RETRY_INTERVAL_MS", "PORTAL_TIMEOUT_S", "BUTTON_HOLD_PORTAL_MS",
    "MAGIC", "CHUNK", "MAX_JPEG",
)

FAILURES: list[str] = []
COUNT = 0


def check(name: str, ok: bool, detail: str = "") -> None:
    global COUNT
    COUNT += 1
    if ok:
        return
    FAILURES.append(f"{name} -> {detail}" if detail else name)
    print(f"[FAIL] {name}" + (f" -> {detail}" if detail else ""))


def normalise(value: str) -> str:
    """Compare numbers by their digits, so '33 000' equals '33000'.

    Documents group thousands for readability and firmware does not. Without
    this the check would fail on presentation, which teaches people to ignore it.
    """
    text = value.strip().lower()
    text = re.sub(r"[\s,_]", "", text)
    return text


def firmware_defines(source: str) -> dict[str, str]:
    """Read #define NAME VALUE and constexpr ... NAME = VALUE from a sketch."""
    found: dict[str, str] = {}
    for match in re.finditer(r"^\s*#define\s+([A-Za-z_][\w]*)\s+(\S+)\s*$",
                             source, re.MULTILINE):
        found[match.group(1)] = match.group(2).rstrip()
    for match in re.finditer(
            r"^\s*constexpr\s+[\w:<>\s]+?\s([A-Za-z_][\w]*)\s*=\s*([^;]+);",
            source, re.MULTILINE):
        found[match.group(1)] = match.group(2).strip()
    return found


def html_problems(source: str) -> tuple[list[str], list[str], list[str]]:
    """Return unclosed tags, duplicate ids, and hrefs that resolve to nothing."""
    void = {"meta", "br", "hr", "img", "input", "link", "path", "rect", "line",
            "circle", "text", "marker", "defs", "use", "stop"}
    ids: list[str] = []
    stack: list[str] = []
    unclosed: list[str] = []

    class Parser(HTMLParser):
        def handle_starttag(self, tag, attrs):
            for key, value in attrs:
                if key == "id" and value:
                    ids.append(value)
            if tag not in void:
                stack.append(tag)

        def handle_startendtag(self, tag, attrs):
            for key, value in attrs:
                if key == "id" and value:
                    ids.append(value)

        def handle_endtag(self, tag):
            if tag in void:
                return
            if tag in stack:
                # Anything still open inside it was never closed.
                index = len(stack) - 1 - stack[::-1].index(tag)
                unclosed.extend(stack[index + 1:])
                del stack[index:]
            else:
                unclosed.append(f"stray </{tag}>")

    Parser(convert_charrefs=True).feed(source)
    duplicates = sorted(k for k, v in collections.Counter(ids).items() if v > 1)
    broken = sorted(a for a in set(re.findall(r'href="#([\w-]+)"', source))
                    if a not in ids)
    return unclosed, duplicates, broken


def pin_table_rows(source: str) -> dict[str, str]:
    """Read the diagram's machine-readable pin table into {symbol: value}."""
    match = re.search(r'<table id="pin-table">(.*?)</table>', source, re.DOTALL)
    if not match:
        return {}
    rows: dict[str, str] = {}
    for row in re.findall(r"<tr>(.*?)</tr>", match.group(1), re.DOTALL):
        cells = [re.sub(r"<[^>]+>", "", c).strip()
                 for c in re.findall(r"<td>(.*?)</td>", row, re.DOTALL)]
        if len(cells) >= 3:
            rows[cells[1]] = cells[2]
    return rows


_SPREADSHEET_NS = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"


def read_workbook(target) -> list[tuple[str, list[list[str]]]]:
    """Read an xlsx into [(sheet name, rows of cell text)].

    Standard library only, because CI installs nothing beyond flask and
    reportlab. xlsx is a zip of XML parts; strings may be shared or inline, and
    the workbook in this repository uses inline, so both are handled. A reader
    that only understood shared strings reported this file as entirely empty,
    which is how a stale chart nearly went unexamined.

    `target` is a Path or bytes.
    """
    if isinstance(target, bytes):
        import io

        source = io.BytesIO(target)
    else:
        source = target
    with zipfile.ZipFile(source) as bundle:
        names = set(bundle.namelist())
        workbook = ElementTree.fromstring(bundle.read("xl/workbook.xml"))
        sheets = [node.get("name") for node in workbook.iter(_SPREADSHEET_NS + "sheet")]
        out: list[tuple[str, list[list[str]]]] = []
        for index, name in enumerate(sheets, 1):
            part = f"xl/worksheets/sheet{index}.xml"
            if part not in names:
                out.append((name or "", []))
                continue
            root = ElementTree.fromstring(bundle.read(part))
            rows: list[list[str]] = []
            for row in root.findall(f".//{_SPREADSHEET_NS}row"):
                cells: list[str] = []
                for cell in row.findall(f"{_SPREADSHEET_NS}c"):
                    inline = cell.find(f"{_SPREADSHEET_NS}is")
                    if inline is not None:
                        cells.append("".join(
                            node.text or ""
                            for node in inline.iter(_SPREADSHEET_NS + "t")))
                        continue
                    value = cell.find(f"{_SPREADSHEET_NS}v")
                    cells.append(value.text if value is not None and value.text
                                 else "")
                rows.append(cells)
            out.append((name or "", rows))
        return out


def main() -> int:
    for path in (DIAGRAM, PIN_CHART, GLASSES_INO, CAM_INO, CANE_DIAGRAM):
        if not path.is_file():
            print(f"[FAIL] {path.relative_to(REPO_ROOT)} is missing")
            return 1

    diagram = DIAGRAM.read_text(encoding="utf-8")
    chart = PIN_CHART.read_text(encoding="utf-8")
    glasses = GLASSES_INO.read_text(encoding="utf-8")
    cam = CAM_INO.read_text(encoding="utf-8")
    pins = firmware_defines(glasses)

    # ------------------------------------------------ the two sketches must agree
    # The camera sends and the main board receives, so the ESP-NOW framing has to
    # be identical. They are separate translation units and nothing else ties them.
    cam_pins = firmware_defines(cam)
    for name in ("MAGIC", "CHUNK"):
        check(f"{name} is identical in the glasses and camera sketches",
              normalise(pins.get(name, "?")) == normalise(cam_pins.get(name, "?")),
              f"glasses={pins.get(name)} camera={cam_pins.get(name)}")

    # --------------------------------------------------------- diagram vs firmware
    for name in PIN_SYMBOLS:
        check(f"the firmware still defines {name}",
              name in pins, "the diagram pins a symbol the sketch no longer has")
    rows = pin_table_rows(diagram)
    check("the diagram's pin table was found and parsed",
          bool(rows), 'no <table id="pin-table"> with rows')

    for name in PIN_SYMBOLS:
        if name not in pins or name not in rows:
            check(f"the diagram documents {name}", name in rows,
                  "missing from the pin table")
            continue
        check(f"the diagram gives {name} the value the firmware defines",
              normalise(rows[name]) == normalise(pins[name]),
              f"diagram says {rows[name]}, BlindSight_Glasses.ino says {pins[name]}")

    undocumented = sorted(set(rows) - set(PIN_SYMBOLS) - set(pins))
    check("every pin-table row names a symbol the firmware defines",
          not undocumented, f"unknown symbols: {undocumented}")

    # The three sensors share one bus and are told apart by address, so a wrong
    # address is not a small error: two sensors answer at once and the bus locks.
    addresses = [pins.get(n, "") for n in ("ADDR_L", "ADDR_C", "ADDR_R")]
    check("the three sensors have three distinct I2C addresses",
          len(set(addresses)) == 3 and "" not in addresses, f"{addresses}")
    check("no sensor keeps the factory address the firmware reassigns away from",
          "0x29" not in [a.lower() for a in addresses], f"{addresses}")

    # Constants quoted in prose and tables. Find the table row each appears in and
    # require the firmware's value in that same row.
    for name in CONSTANTS:
        if name not in pins:
            check(f"the firmware still defines {name}", False, "gone from the sketch")
            continue
        want = normalise(pins[name])
        rows_with_name = [
            normalised for normalised in
            (normalise(re.sub(r"<[^>]+>", " ", r))
             for r in re.findall(r"<tr>(.*?)</tr>", diagram, re.DOTALL))
            if normalise(name) in normalised
        ]
        check(f"the diagram quotes {name} = {pins[name]}",
              any(want in r for r in rows_with_name),
              f"the rows naming it do not contain {pins[name]}")

    # ----------------------------------------------------- documents must not drift
    # Two documents describing the same board is how a builder gets a contradiction.
    for name in ("ADDR_L", "ADDR_C", "ADDR_R"):
        check(f"the pin chart agrees on {pins.get(name)}",
              normalise(pins.get(name, "@@")) in normalise(chart),
              f"{pins.get(name)} is not in GLASSES_V1_PIN_CHART.md")
    for name in ("I2C_SDA", "I2C_SCL"):
        check(f"the pin chart names the GPIO for {name}",
              normalise(pins.get(name, "@@")) in normalise(chart),
              f"{pins.get(name)} is not in GLASSES_V1_PIN_CHART.md")
    check("the pin chart records the onboard XSHUT/GPIO1 pull-ups",
          "XSHUT and GPIO1" in chart and "onboard pull-ups" in chart,
          "the pull-ups are on XSHUT/GPIO1, not the I2C lines")
    check("the pin chart requires separate SDA/SCL pull-ups",
          "SDA/SCL need separate pull-ups" in chart,
          "XSHUT/GPIO1 pull-ups do not bias the I2C bus")
    check("the pin chart does not tell a builder to add an XSHUT pulldown",
          "10 kΩ pulldown on each XSHUT" not in chart)
    check("the diagram records the onboard XSHUT/GPIO1 pull-ups",
          "XSHUT and GPIO1" in diagram and "onboard pull-ups" in diagram,
          "the pull-ups are on XSHUT/GPIO1, not the I2C lines")
    check("the diagram requires separate SDA/SCL pull-ups",
          "NOT SDA/SCL" in diagram and "separate pull-ups" in diagram,
          "a reader must not mistake XSHUT/GPIO1 pull-ups for I2C bias")
    check("the diagram explains why the addresses are assigned at boot",
          "0x29" in diagram and "power up" in diagram)

    # ------------------------------------------------ firmware behaviour, not just pins
    # The pull-up correction is only safe if the code really does isolate each
    # sensor before waking the next one. Check the order in initToF(), and check
    # the clocks the docs promise are the clocks the firmware uses.
    check("the firmware defines the 100 kHz init clock",
          pins.get("I2C_INIT_CLOCK_HZ") == "100000", str(pins.get("I2C_INIT_CLOCK_HZ")))
    check("the firmware defines the 400 kHz run clock",
          pins.get("I2C_RUN_CLOCK_HZ") == "400000", str(pins.get("I2C_RUN_CLOCK_HZ")))
    ino_source = GLASSES_INO.read_text(encoding="utf-8")
    init_start = ino_source.find("void initToF()")
    init_end = ino_source.find("float readCm", init_start)
    init_body = ino_source[init_start:init_end] if init_start >= 0 and init_end > init_start else ""
    check("the firmware holds every sensor in reset before starting I2C",
          "holdAllToFInReset();" in init_body
          and init_body.find("holdAllToFInReset();") < init_body.find("Wire.begin"),
          "all onboard XSHUT pull-ups would otherwise wake sensors at 0x29")
    check("the firmware checks the factory address before library init",
          "i2cPing(0x29)" in init_body)
    check("the firmware verifies each newly assigned address",
          "i2cPing(tofAddr[i])" in init_body)
    check("the firmware returns a failed sensor to shutdown",
          "digitalWrite(xshutPin[i], LOW);" in init_body,
          "leaving it awake at 0x29 collides with the next sensor")
    check("the firmware retries a failed 400 kHz bus at 100 kHz",
          "retrying at 100 kHz" in init_body)

    # ------------------------------------------------- public/docs clock and pull-up claims
    check("the pin chart documents 100 kHz init and 400 kHz fallback behaviour",
          "100 kHz" in chart and "400 kHz" in chart
          and "falls back to 100 kHz" in chart)
    check("the diagram documents 100 kHz init and 400 kHz fallback behaviour",
          "100 kHz init + fallback" in diagram and "failed sensor" in diagram)
    index_html = INDEX_HTML.read_text(encoding="utf-8")
    check("the public hardware page documents the I2C clock strategy",
          "100 kHz boot/addressing" in index_html
          and "400 kHz ranging" in index_html
          and "automatic 100 kHz fallback" in index_html)
    check("the public hardware page separates XSHUT/GPIO1 from I2C pull-ups",
          "separate SDA/SCL pull-ups" in index_html
          and "XSHUT/GPIO1 pull-ups" in index_html)
    technical_html = TECHNICAL_HTML.read_text(encoding="utf-8")
    check("the technical hardware page documents XSHUT isolation and clocks",
          "holds every XSHUT low" in technical_html
          and "assigns 0x30/0x31/0x32 at 100 kHz" in technical_html
          and "tries 400 kHz ranging" in technical_html
          and "returns a failed sensor to shutdown" in technical_html
          and "module pull-ups are on XSHUT and GPIO1" in technical_html)
    quickstart = QUICKSTART.read_text(encoding="utf-8")
    check("the quickstart warns about XSHUT/GPIO1 versus I2C pull-ups",
          "holds all XSHUT lines low" in quickstart
          and "100 kHz fallback" in quickstart
          and "XSHUT/GPIO1, not SDA/SCL" in quickstart)
    readme = README.read_text(encoding="utf-8")
    check("the README keeps the XSHUT/GPIO1 and I2C pull-up distinction",
          "onboard pull-ups on **XSHUT and" in readme
          and "GPIO1**" in readme
          and "do **not** bias the I²C bus" in readme)
    software_map = SOFTWARE_MAP.read_text(encoding="utf-8")
    check("the software map tracks the firmware isolation and clock contract",
          "failed sensor is held in shutdown" in software_map
          and "boot/addressing uses 100 kHz" in software_map
          and "ranging tries 400 kHz" in software_map)
    check("the software map names only the four shipped reply languages",
          "four shipped reply languages" in software_map
          and "7 languages" not in software_map)
    report = PROJECT_REPORT.read_text(encoding="utf-8")
    check("the project report describes the current firmware bring-up contract",
          "holds all XSHUT lines low" in report
          and "returns a failed sensor to shutdown" in report
          and "addresses sensors at 100 kHz" in report
          and "400 kHz for ranging" in report)
    search_index = SEARCH_INDEX.read_text(encoding="utf-8")
    check("the public search index does not advertise a wake word or 7 languages",
          "Tap-to-speak, memory, 4 reply languages" in search_index
          and "Wake word continuous listening" not in search_index
          and "7 neural languages" not in search_index)
    firmware_variants = FIRMWARE_VARIANTS.read_text(encoding="utf-8")
    check("the firmware variant guide documents failure isolation and clocks",
          "failed sensor" in firmware_variants
          and "100 kHz" in firmware_variants
          and "400 kHz" in firmware_variants)
    glasses_readme = GLASSES_README.read_text(encoding="utf-8")
    check("the glasses firmware README documents failure isolation and clocks",
          "failed sensor" in glasses_readme
          and "100 kHz" in glasses_readme
          and "400 kHz" in glasses_readme)

    # The cane diagram describes different hardware. If it ever starts mentioning
    # the lasers, the two diagrams have been conflated.
    cane = CANE_DIAGRAM.read_text(encoding="utf-8")
    check("the cane diagram still describes the cane, not the glasses",
          "VL53L0X" not in cane,
          "Blindsight_Wiring_Diagram_v2.html is the HC-SR04 build")
    # The glasses diagram mentions the cane honestly - the demonstrated reflex tier
    # ran on that board, and a reader is entitled to know these are different builds.
    # What it must not do is describe the glasses themselves as ultrasonic, so every
    # mention has to sit next to the word that identifies it as the other hardware.
    stray = [m.start() for m in re.finditer(r"HC-SR04", diagram)
             if "cane" not in diagram[max(0, m.start() - 90):m.start() + 90].lower()]
    check("every HC-SR04 mention in the diagram identifies it as the cane build",
          not stray, f"{len(stray)} mention(s) describe this build as ultrasonic")

    # ------------------------------------------------- spoken text must match the gate
    # tools/verify_wav.py pins what each clip says. The diagram prints that text next
    # to a distance band; if the two disagree a builder is told the wrong thing about
    # which way to step.
    for stem, text in EXPECTED_TEXT.items():
        if stem == "analysing":
            continue
        check(f"the diagram quotes {stem}.wav exactly as verify_wav.py pins it",
              text in diagram, f'expected "{text}"')
    check("the diagram says a clip names the direction to move to, not the hazard side",
          "names the direction to move to" in diagram)
    check("the diagram gives the hazard-on-the-left example that proves it",
          re.search(r"hazard[^.]{0,40}left[^.]{0,60}right\.wav", diagram,
                    re.IGNORECASE | re.DOTALL) is not None)

    # ------------------------------------------------------------- honesty about state
    # The glasses compile in CI and have never been built. A diagram that reads like
    # a record of a working device invites someone to trust numbers that were never
    # measured.
    check("the diagram says the glasses have never been assembled",
          "never been assembled" in diagram)
    check("the diagram says the demonstrated reflex tier ran on the cane board",
          "HC-SR04 cane" in diagram or "earlier HC-SR04" in diagram)
    check("the diagram labels the checklist as a plan, not a passed test",
          "not as a record of a passed test" in diagram)

    # Security claims. The gateway serves plain HTTP with no token check; the project
    # documentation claimed otherwise for several revisions. Conditional, so adding
    # TLS or auth later passes and only claiming them without them fails.
    server = (REPO_ROOT / "edge_server/server.py").read_text(encoding="utf-8")
    unit = (REPO_ROOT / "edge_server/blindsight-voice.service").read_text(encoding="utf-8")
    # Scoped to the Pi section on purpose. The web app really is served over HTTPS,
    # and that fact is what makes it unable to call this gateway, so a global ban on
    # the phrase would fail on a true and load-bearing sentence.
    check("the Pi section is present to scope the gateway claims",
          'id="pi"' in diagram and 'id="timing"' in diagram)
    pi_section = diagram.split('id="pi"', 1)[-1].split('id="timing"', 1)[0]
    check("the gateway section claims TLS only if the gateway serves it",
          "ssl_context" in server or "over HTTPS" not in pi_section,
          "server.py has no ssl_context")
    check("the gateway section names the missing ssl_context",
          "ssl_context" in pi_section)
    # "token-gated" cannot be true of any component in this repository, so unlike
    # "over HTTPS" it is banned everywhere rather than in one section.
    check("nothing in the diagram claims token-gated APIs",
          "BLINDSIGHT_API_TOKEN" in server or "token-gated" not in diagram,
          "no route reads BLINDSIGHT_API_TOKEN")
    check("the diagram claims gunicorn only if the service starts it",
          "gunicorn" in unit or "systemd service with gunicorn" not in diagram,
          "ExecStart runs python server.py")
    # Tied to the unit in both directions. The diagram described Flask's development
    # server accurately while the unit ran it, and would have gone on describing it
    # after the unit moved to gunicorn - a documentation claim that only fails when
    # someone remembers to check it is not a check.
    if "gunicorn" in unit:
        check("the diagram names the entry point the service actually starts",
              "wsgi:app" in diagram, "the unit runs gunicorn wsgi:app")
        check("the diagram explains why the service is pinned to one worker",
              "--workers 1" in diagram and "locks stop locking" in diagram,
              "the gateway keeps MIC_LOCK, ASSISTANT_LOCK and the frame store in "
              "process memory, so extra workers silently break them")
    else:
        check("the diagram does not claim a gunicorn service the unit does not run",
              "wsgi:app" not in diagram)

    # Same treatment for authentication, which is now implemented but off by default.
    # The earlier version demanded the flat phrase "no authentication", so it would
    # have kept passing on a diagram denying a protection the gateway can provide.
    auth_implemented = ("BLINDSIGHT_API_TOKEN" in server
                        and "enforce_access_policy" in server)
    if auth_implemented:
        check("the diagram says the gateway is open by default, not that it has no auth",
              "open by default" in diagram,
              "BLINDSIGHT_API_TOKEN is enforced by enforce_access_policy()")
        check("the diagram names the token variable and a route it covers",
              "BLINDSIGHT_API_TOKEN" in diagram and "/api/latest-frame" in diagram)
        check("the diagram names the rate-limit variable",
              "BLINDSIGHT_CHAT_RATE_LIMIT" in diagram)
        # Bidirectional, because the honest answer changed when the UI gained a
        # field. Before that, the diagram had to warn that enabling auth silently
        # dropped the phone to offline answers. The opposite warning is now the
        # false one, so it must be gone and the real location named instead.
        settings_dialog = (REPO_ROOT
                           / "app/src/main/java/com/example/ui/components/"
                             "SettingsDialog.kt").read_text(encoding="utf-8")
        android_has_token_field = "onGatewayTokenChange" in settings_dialog
        if android_has_token_field:
            check("the diagram no longer says the phone cannot take a token",
                  "no settings field" not in diagram,
                  "SettingsDialog.kt now has a masked Gateway token field")
            check("the diagram says where to enter the gateway token on the phone",
                  "Gateway token" in diagram and "Settings" in diagram,
                  "a token nobody can enter is still an open gateway")
        else:
            check("the diagram warns that the Android app cannot send a token yet",
                  "no settings field" in diagram,
                  "enabling it would silently drop the phone to its offline answers")
        check("the diagram says a token is not encryption",
              "not encryption" in diagram,
              "the token still crosses the LAN in clear text without TLS")
    else:
        check("the diagram states plainly that the gateway has no authentication",
              "no authentication" in diagram)
    check("the diagram records that the security variables were once phantom",
          "read by nothing" in diagram,
          "both were documented and unenforced, which reads as protection")

    # The web app has no gateway client. If that changes the note should too, but
    # until then the diagram must not imply the PWA is wired to the Pi.
    # Bidirectional on purpose. The first version of this check only fired while the
    # web app was disconnected, so wiring the gateway up made it pass no matter what
    # the diagram then said - and the diagram went on claiming nothing in src/
    # contacts the Pi, which the same commit had just made false.
    web = "\n".join(p.read_text(encoding="utf-8")
                    for p in sorted((REPO_ROOT / "src").rglob("*.ts*")))
    wired = "/api/chat" in web and "getGatewayUrl" in web
    check("the diagram describes the web app's gateway link as it actually is",
          (wired and "wired to this gateway" in diagram
           and "not part of this circuit" not in diagram)
          or (not wired and "not part of this circuit" in diagram),
          "src/ and the diagram disagree about whether the web app reaches the Pi")
    if wired:
        for route in ("/api/health", "/api/latest-frame", "/api/chat"):
            check(f"the diagram names the {route} call the web app really makes",
                  route in diagram and route in web,
                  "a route one side does not mention")
        check("the diagram says the AI path has no guessed LAN address",
              "no hardcoded LAN fallback" in diagram)
        check("the diagram states the browser rule that still blocks the hosted app",
              "may not call an HTTP origin" in diagram)

    # ------------------------------------------------------------------ well-formedness
    unclosed, duplicates, broken = html_problems(diagram)
    check("the diagram has no unclosed or stray tags", not unclosed, str(unclosed[:6]))
    check("the diagram has no duplicate element ids", not duplicates, str(duplicates))
    check("every in-page anchor in the diagram resolves", not broken, str(broken))
    check("the diagram is reachable from a reader's table of contents",
          re.search(r'href="#pin-table"|id="contents"', diagram) is not None)

    # ----------------------------------------------------- the Excel pin chart
    # This workbook existed for a long time describing three HC-SR04 ultrasonic
    # sensors: GPIO 13/14/27 wired as TRIG outputs, three ECHO lines through
    # soldered voltage dividers into GPIO 34/35/39, and the sensors on the 5 V
    # bus. The firmware drives three VL53L0X laser sensors instead, on those same
    # three pins as XSHUT, over an I2C bus the workbook never mentioned. No tool
    # read the file and no document linked to it, so nothing noticed.
    #
    # It is now generated from the sketches by tools/make_pin_chart_xlsx.py and
    # checked here. The comparisons are against parsed cell CONTENT, never file
    # bytes: zip output depends on the zlib build, so a byte comparison would
    # fail on a runner that happens to compress differently.
    check("the Excel pin chart exists", PIN_XLSX.is_file(),
          f"{PIN_XLSX.name} is missing from docs/hardware/")
    sheets: dict[str, list[list[str]]] = {}
    if PIN_XLSX.is_file():
        try:
            sheets = dict(read_workbook(PIN_XLSX))
        except (zipfile.BadZipFile, ElementTree.ParseError, KeyError,
                IndexError) as exc:
            # A corrupt or truncated workbook must be reported as a failed check,
            # not raised: an unhandled exception here would abort the run and the
            # remaining hardware checks would silently never happen.
            check("the Excel pin chart is a readable workbook", False, repr(exc))
    if sheets:
        check("the Excel pin chart has the sheets a builder needs",
              {"Main ESP32 pins", "VL53L0X sensors", "Build checklist"} <= set(sheets),
              f"found {sorted(sheets)}")

        def cell_text(sheet: str) -> str:
            return " ".join(" ".join(row) for row in sheets.get(sheet, []))

        def rows_containing(sheet: str, needle: str) -> list[list[str]]:
            return [row for row in sheets.get(sheet, [])
                    if any(needle in (cell or "") for cell in row)]

        main_sheet, sensor_sheet = "Main ESP32 pins", "VL53L0X sensors"
        for name in ("I2C_SDA", "I2C_SCL", "XSHUT_L", "XSHUT_C", "XSHUT_R",
                     "BUTTON", "I2S_BCK", "I2S_WS", "I2S_DIN"):
            if name not in pins:
                continue
            want = pins[name]
            # The symbol and its firmware value must sit on the SAME row. Two
            # separate searches would pass on a sheet that listed the symbol in
            # one place and an unrelated pin number in another.
            matches = [row for row in sheets.get(main_sheet, [])
                       if any(name == (cell or "").strip() for cell in row)
                       and any(want == re.sub(r"^GPIO\s*", "", cell or "").strip()
                               for cell in row)]
            check(f"the Excel chart wires {name} to GPIO {want}", bool(matches),
                  f"no row pairs {name} with {want}")

        for role, xshut, addr in (("LEFT", "XSHUT_L", "ADDR_L"),
                                  ("CENTRE", "XSHUT_C", "ADDR_C"),
                                  ("RIGHT", "XSHUT_R", "ADDR_R")):
            if xshut not in pins or addr not in pins:
                continue
            rows = rows_containing(sensor_sheet, role)
            check(f"the Excel chart documents the {role} VL53L0X", bool(rows),
                  f"no row for {role} on the sensor sheet")
            joined = " ".join(" ".join(r) for r in rows)
            check(f"the {role} sensor row gives XSHUT GPIO {pins[xshut]}",
                  pins[xshut] in joined, joined[:80])
            check(f"the {role} sensor row gives address {pins[addr]}",
                  pins[addr].lower() in joined.lower(), joined[:80])
            check(f"the {role} sensor row puts VCC on 3V3, not the 5 V bus",
                  "3V3" in joined, joined[:80])

        # Scoped to the sensor sheet on purpose. The first sheet legitimately
        # names the old HC-SR04 wiring in a table that says DO NOT BUILD IT, so a
        # repository-wide ban on those words would fail on the warning that
        # exists to prevent the mistake.
        sensors = cell_text(sensor_sheet)
        check("the sensor sheet does not tell anyone to use the 5 V bus",
              "5 V BUS" not in sensors.upper() and "5V BUS" not in sensors.upper(),
              "a VL53L0X on the 5 V rail is out of spec")
        check("the sensor sheet never asks for an ECHO divider",
              "ECHO" not in sensors.upper(),
              "a VL53L0X has no echo pin; only an HC-SR04 does")
        check("the sensor sheet records the onboard XSHUT/GPIO1 pull-ups",
              "onboard" in sensors.lower()
              and "XSHUT and GPIO1" in sensors
              and "NOT SDA/SCL" in sensors,
              "the pull-ups are on XSHUT/GPIO1, not the I2C lines")
        check("the sensor sheet rules out external XSHUT pulldowns",
              "Do not fit external XSHUT pulldowns" in sensors,
              "an external pulldown fights the onboard pull-up")
        check("the sensor sheet requires separate SDA/SCL pull-ups",
              "SDA and SCL still need separate pull-ups" in sensors,
              "XSHUT/GPIO1 pull-ups do not bias the I2C bus")
        check("the sensor sheet documents the firmware clock and isolation behaviour",
              "Address assignment runs at 100 kHz" in sensors
              and "Normal ranging tries 400 kHz" in sensors
              and "returned to shutdown" in sensors,
              "the workbook must describe the current firmware, not the old boot sequence")

        # Row-scoped, not a search of the whole sheet. "GPIO 21" appears in the
        # checklist for the SDA wire; a sheet-wide substring test would also pass
        # if that row were deleted while some other row mentioned the same pin,
        # and it passed a mutation that rewrote the SDA row's destination. A
        # checklist row has to name BOTH ends of the wire to count as that wire.
        checklist_rows = sheets.get("Build checklist", [])

        def wire_listed(pin_value: str, destination: str) -> bool:
            return any(pin_value in " ".join(row) and destination in " ".join(row)
                       for row in checklist_rows)

        for name, destination in (("I2C_SDA", "SDA"), ("I2C_SCL", "SCL")):
            if name in pins:
                check(f"the build checklist includes the {name} wire",
                      wire_listed(f"GPIO {pins[name]}", destination),
                      f"no row pairs GPIO {pins[name]} with {destination}; a "
                      "connection missing from the checklist does not get made")
        for name in ("XSHUT_L", "XSHUT_C", "XSHUT_R"):
            if name in pins:
                check(f"the build checklist includes the {name} wire",
                      wire_listed(f"GPIO {pins[name]}", "XSHUT"),
                      f"no row pairs GPIO {pins[name]} with an XSHUT pin")
        checklist_text = " ".join(" ".join(row) for row in checklist_rows)
        check("the build checklist requires separate SDA/SCL pull-ups",
              "pull-up to 3V3" in checklist_text,
              "XSHUT/GPIO1 pull-ups do not bias the I2C bus")
        check("the build checklist does not ask for XSHUT pulldowns",
              "xshut to gnd" not in checklist_text.lower())
        check("the build checklist includes the 3V3 supply for the sensors",
              wire_listed("3V3", "VL53L0X"),
              "the sensors must not be fed from the 5 V bus")

        # Currency: regenerate in memory and compare content. Run as a subprocess
        # because the generator imports this module, and importing it back here
        # would be circular.
        if PIN_XLSX_GENERATOR.is_file():
            result = subprocess.run(
                [sys.executable, str(PIN_XLSX_GENERATOR), "--check"],
                capture_output=True, text=True, timeout=120, check=False)
            check("the Excel pin chart is current with the firmware",
                  result.returncode == 0,
                  (result.stdout + result.stderr).strip()[:200])
        else:
            check("the Excel pin chart generator exists", False,
                  "tools/make_pin_chart_xlsx.py is missing")

    # ------------------------------------------------------------------- discoverability
    # A diagram nobody links to is a diagram nobody reads. It must be named by the
    # documents a builder actually opens.
    for doc in ("README.md", "QUICKSTART.md", "docs/hardware/GLASSES_V1_PIN_CHART.md",
                "docs/PROJECT_REPORT.md"):
        path = REPO_ROOT / doc
        if not path.is_file():
            check(f"{doc} exists", False)
            continue
        text = path.read_text(encoding="utf-8")
        check(f"{doc} links to the glasses circuit diagram",
              DIAGRAM.name in text, f"{DIAGRAM.name} is never mentioned")
        # The stale HC-SR04 workbook survived partly because nothing pointed at
        # it, so nobody compared it with anything. It is held to the same rule.
        check(f"{doc} links to the Excel pin chart",
              PIN_XLSX.name in text, f"{PIN_XLSX.name} is never mentioned")

    print(f"{COUNT - len(FAILURES)}/{COUNT} hardware-document checks passed")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    raise SystemExit(main())
