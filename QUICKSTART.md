# BlindSight — get it running in 3 steps

Everything lives on GitHub already (branch `main`). You do not need to be a
programmer for this page.

## Step 1 — get the files (once)

Pick either way:

* **No git installed?** Open <https://github.com/devrift/BlindSight>, click the
  green **Code** button, choose **Download ZIP**, and unpack it anywhere
  (for example `C:\BlindSight`).
* **With git:** `git clone https://github.com/devrift/BlindSight.git`

To update later: download a fresh ZIP, or run `git pull` inside the folder.

## Step 2 — start it (every time)

* **Windows:** double-click `start_blindsight.bat`. The first run installs
  everything (a minute or two); afterwards it opens
  <http://localhost:5000> in your browser by itself.
* **Raspberry Pi / Linux:** `./start_blindsight.sh`
* **Any other setup:**
  ```
  python -m venv .venv
  .venv\Scripts\pip install -r edge_server\requirements.txt   (Windows)
  .venv\Scripts\python edge_server\server.py                  (Windows)
  ```

Keep the window/terminal open while using the app.

## Step 3 — use it

* On the computer: <http://localhost:5000>
* On your phone (same Wi-Fi): `http://<the computer's IP>:5000`
  (`server.py` prints `Starting BlindSight AI Gateway on http://0.0.0.0:5000` —
  `0.0.0.0` means "every interface", so put the Pi's own LAN address in the
  browser, not that one)
* **Android phone (Chrome or Edge):** use the `http://` address above, allow the
  microphone, then say **“hey BlindSight”** and ask your question — or tap the big
  button, or type. There is no certificate to accept: the gateway serves plain
  HTTP and this repository contains no TLS code. Note that browsers only expose
  the microphone and camera in a *secure context*, which means `localhost` or
  HTTPS — over `http://<LAN-IP>:5000` a phone browser will refuse them, so voice
  and camera need the Android app, which permits cleartext traffic, or a gateway
  serving HTTPS. Text queries work either way.
* **iPhone / iPad (Safari):** Apple does not let any web app listen for a wake
  word, so BlindSight tells you what to do instead: tap the big button, then
  tap the **microphone on the iPhone keyboard** to dictate, then tap Ask.
  Answers are still spoken back in the same human-sounding voice.
* **Windows computer (Chrome or Edge):** everything works on
  <http://localhost:5000> — the easiest way to test before deploying to a Pi.
* Say `help` and it reads every command aloud. `remember …`, `what do you
  remember?`, `language hindi`, `stop` all work with no internet.

## Optional — real cloud answers

1. Copy `edge_server/.env.example` to `edge_server/.env`.
2. Put your Groq key in it: `GROQ_API_KEY=gsk_your_own_key`. That is the variable
   the gateway reads. An earlier version of this guide said
   `OPENROUTER_API_KEY=sk-or-...`, which nothing in the repository has ever read —
   a key put there did nothing at all, and cloud questions went on failing while
   looking configured.
3. Install the dependencies with `pip install -r edge_server/requirements.txt`,
   then restart `python edge_server/server.py`. `python-dotenv` is in that list
   and it matters: the `.env` loader is wrapped in `except ImportError: pass`, so
   without it the gateway starts, looks configured, and never reads the file.
   To run it as a proper service instead of a bench test, use
   `gunicorn --workers 1 --threads 8 --timeout 120 wsgi:app` from inside
   `edge_server/` — that is what `blindsight-voice.service` does. One worker only:
   the gateway keeps its locks and its last frame in process memory.

Without a key the app still works; cloud questions get an honest
`503 no_groq_key` rather than an invented answer.

The gateway is **open to your whole network** and serves plain HTTP until you set
`BLINDSIGHT_API_TOKEN` and `BLINDSIGHT_CHAT_RATE_LIMIT` in that same `.env`. It
prints on every start which of the two are active. Generate the token with
`python3 -c "import secrets; print(secrets.token_urlsafe(24))"`, then put the same
value in the Android app under Settings → BlindSight Hardware → Gateway token,
and in the web app's edge camera modal if you use the browser companion. A client
without it gets a 401 and falls back to its offline answers rather than failing
silently. The token is sent in clear text over HTTP, so use it on a network you
control, not as a substitute for TLS.

## Using Antigravity or another editor?

Just open the unpacked folder as the project. Nothing else is required — the
starter scripts and the server are plain files inside it.

## Building the hardware?

This guide covers the software. If you are assembling the device itself, start
with the circuit diagram rather than with the firmware:

* **Glasses** — 3× VL53L0X laser ranging, ESP32 DevKit V1, ESP32-CAM with OV2640,
  and the Raspberry Pi gateway:
  [`docs/hardware/BlindSight_Glasses_Circuit_v3.html`](docs/hardware/BlindSight_Glasses_Circuit_v3.html).
  Open it in any browser. It carries the power tree, the camera flashing order,
  the BLE and ESP-NOW contracts, and a pre-power checklist to run with a
  multimeter before the first switch-on. The firmware holds all XSHUT lines low
  before I2C, assigns addresses at 100 kHz, and tries 400 kHz for ranging with
  a 100 kHz fallback. The module pull-ups are on XSHUT/GPIO1, not SDA/SCL;
  verify the separate I2C pull-ups and do not fit the old XSHUT pulldowns.
* Pin numbers in table form:
  [`docs/hardware/GLASSES_V1_PIN_CHART.md`](docs/hardware/GLASSES_V1_PIN_CHART.md).
* The same pins as a spreadsheet with a tick-off build checklist, for printing or
  for working through at the bench:
  [`docs/hardware/Blindsight_Pin_Connection_Chart.xlsx`](docs/hardware/Blindsight_Pin_Connection_Chart.xlsx).
  Generated from the firmware, not typed — `python3 tools/make_pin_chart_xlsx.py`
  rewrites it if a pin ever changes.
* **Cane** — the earlier 3× HC-SR04 ultrasonic build:
  [`docs/hardware/Blindsight_Wiring_Diagram_v2.html`](docs/hardware/Blindsight_Wiring_Diagram_v2.html).

The diagram states plainly which parts have been built and which have not. Read
that before trusting any number on it: the glasses have never been assembled, and
the reflex tier that was actually demonstrated ran on the cane board.
