#!/usr/bin/env python3
"""Honesty and safety tests for the BlindSight edge gateway.

Target: edge_server/server.py

Why this file exists
--------------------
The gateway is the component that tells a blind person what is in front of
them. It once contained a single missing import (`json`), which made EVERY
JSON-bodied /analyse request raise NameError. That exception was swallowed by a
bare `except Exception` which then answered:

    {"success": true, "instruction": "Path ahead appears clear.",
     "audio_url": "/audio/clear.wav"}

So a crash was announced to the user as a safe, clear path - the worst possible
failure mode for a mobility aid, and completely invisible in testing because the
HTTP status stayed 200.

These tests pin the opposite contract:

  1. When the gateway cannot actually see, it must say so.
  2. "success" may only be true when inference really ran.
  3. A failure must point the glasses at the CAUTIOUS clip, never the clear one.
  4. No route may be talked into serving a file outside the audio directories.

Run locally:  pip install flask && python tools/test_edge_server.py
CI runs this on every push (.github/workflows/ci.yml).
"""

from __future__ import annotations

import base64
import contextlib
import hashlib
import importlib
import importlib.util
import inspect
import json
import os
import re
import struct
import subprocess
import sys
import tempfile
import threading
import zipfile
from pathlib import Path
from typing import ClassVar

REPO_ROOT = Path(__file__).resolve().parent.parent
EDGE_DIR = REPO_ROOT / "edge_server"

if str(EDGE_DIR) not in sys.path:
    sys.path.insert(0, str(EDGE_DIR))

# A JPEG is only accepted when it is longer than 100 bytes, so build a payload
# that is big enough to be treated as a real frame without needing PIL.
FAKE_JPEG = b"\xff\xd8\xff\xe0" + b"blindSightTestFrame" * 12 + b"\xff\xd9"

RESULTS: list[tuple[str, str]] = []


def check(name: str, condition: bool, detail: str = "") -> None:
    """Record one assertion. Failures are reported at the end, not raised."""
    RESULTS.append((name, "PASS" if condition else f"FAIL {detail}"))


def load_server():
    """Import the gateway with its optional engines absent (degraded mode).

    jarvis_voice and vision_ai need heavy dependencies (onnxruntime, cv2,
    edge-tts). Without them the server must still start and must still be
    honest - which is exactly the configuration these tests target.
    """
    server = importlib.import_module("server")
    return server


def main() -> int:
    try:
        import flask  # noqa: F401
    except ImportError:
        print("SKIP: flask is not installed (pip install flask)")
        return 0

    server = load_server()
    app = server.app
    app.testing = True
    # app.testing makes Flask re-raise unhandled route exceptions, so one route
    # that blows up takes the whole run with it: the process dies, every later
    # check is lost, and the output shows no failure at all - which reads exactly
    # like "nothing caught it". That is how a mutation which removed a guard from
    # /api/llm first presented itself. With propagation off, the same bug becomes a
    # 500 response and the check that cares reports a clean FAIL with the status.
    app.config["PROPAGATE_EXCEPTIONS"] = False
    client = app.test_client()

    # Isolate the shared frame file so tests never touch a real capture.
    tmpdir = tempfile.mkdtemp(prefix="blindsight-edge-test-")
    server.LATEST_FRAME = Path(tmpdir) / "latest.jpg"
    server.last_frame_timestamp = 0.0
    server.last_vision_description = ""

    # ---------------------------------------------------------------- module
    check(
        "server imports json (regression: NameError masqueraded as clear path)",
        hasattr(server, "json"),
    )
    check(
        "no optimistic default vision description",
        server.last_vision_description == "",
        f"got {server.last_vision_description!r}",
    )

    # ---------------------------------------------------------------- health
    resp = client.get("/health")
    body = resp.get_json() or {}
    check("health responds 200", resp.status_code == 200, str(resp.status_code))
    check(
        "health reports a real frame age",
        "frame_age_seconds" in body,
        str(sorted(body.keys())),
    )
    check(
        "health says the vision model is missing instead of ready",
        body.get("tier1_edge_reflex") == "model_missing",
        str(body.get("tier1_edge_reflex")),
    )

    # ------------------------------------------------- /analyse (safety core)
    resp = client.post(
        "/analyse",
        data=json.dumps({"image": base64.b64encode(FAKE_JPEG).decode()}),
        content_type="application/json",
    )
    body = resp.get_json() or {}
    check(
        "analyse accepts a JSON body without a 500 (the old NameError path)",
        resp.status_code == 200,
        f"status {resp.status_code}",
    )
    check(
        "analyse does NOT claim success when no model ran",
        body.get("success") is False,
        f"success={body.get('success')}",
    )
    check(
        "analyse never says the path is clear when it cannot see",
        "clear" not in str(body.get("instruction", "")).lower(),
        f"instruction={body.get('instruction')!r}",
    )
    check(
        "analyse points at the cautious clip on failure",
        body.get("audio_url") == "/audio/careful.wav",
        f"audio_url={body.get('audio_url')}",
    )
    check(
        "analyse flags itself degraded on failure",
        body.get("degraded") is True,
        str(body.get("degraded")),
    )

    resp = client.post("/analyse", data=b"tiny", content_type="image/jpeg")
    check(
        "analyse rejects an unusable payload with 400",
        resp.status_code == 400,
        str(resp.status_code),
    )

    resp = client.post("/analyse", data=FAKE_JPEG, content_type="image/jpeg")
    body = resp.get_json() or {}
    check(
        "analyse of raw bytes is honest too",
        body.get("success") is False and body.get("audio_url") == "/audio/careful.wav",
        str(body),
    )

    # ------------------------------------------------------- /api/upload-frame
    # The /analyse calls above stored a frame, so reset to the genuine
    # "camera has never posted anything" state before asserting the 404.
    server.LATEST_FRAME.unlink(missing_ok=True)
    server.last_frame_timestamp = 0.0

    resp = client.get("/api/latest-frame")
    body = resp.get_json() or {}
    check(
        "latest-frame 404s before any frame exists",
        resp.status_code == 404,
        str(resp.status_code),
    )
    check(
        "latest-frame says honestly that no frame was captured",
        body.get("frame_age_seconds") == -1.0,
        str(body),
    )

    resp = client.post("/api/upload-frame", data=FAKE_JPEG, content_type="image/jpeg")
    body = resp.get_json() or {}
    check("upload-frame stores a frame", body.get("ok") is True, str(body))
    check(
        "upload-frame wrote atomically to the isolated path",
        server.LATEST_FRAME.is_file(),
        str(server.LATEST_FRAME),
    )
    check(
        "no half-written temp file is left behind",
        not server.LATEST_FRAME.with_suffix(".jpg.tmp").exists(),
    )

    resp = client.get("/api/latest-frame")
    check(
        "latest-frame serves the stored frame",
        resp.status_code == 200 and resp.data == FAKE_JPEG,
        str(resp.status_code),
    )
    check(
        "latest-frame reports its real age so clients can be honest",
        "X-Frame-Age-Seconds" in resp.headers,
        str(list(resp.headers.keys())),
    )

    resp = client.post("/api/upload-frame", data=b"nope", content_type="image/jpeg")
    check(
        "upload-frame rejects junk with 400",
        resp.status_code == 400,
        str(resp.status_code),
    )

    # ------------------------------------------------------------- /api/chat
    resp = client.post(
        "/api/chat",
        data=json.dumps({"prompt": "describe what is in front of me", "lang": "en"}),
        content_type="application/json",
    )
    body = resp.get_json() or {}
    check("chat responds 200", resp.status_code == 200, str(resp.status_code))
    check(
        "chat reports degraded when the engine is not loaded",
        body.get("degraded") is True,
        str(body.get("degraded")),
    )
    check(
        "chat does not claim sensors are monitoring when the Pi has none",
        "monitoring your path" not in str(body.get("reply", "")).lower(),
        f"reply={body.get('reply')!r}",
    )
    check(
        "chat reply is never empty",
        bool(str(body.get("reply", "")).strip()),
        str(body),
    )

    resp = client.post("/api/chat", data="{}", content_type="application/json")
    check(
        "chat rejects an empty request with 400",
        resp.status_code == 400,
        str(resp.status_code),
    )

    # ------------------------------------------------------- /audio traversal
    resp = client.get("/audio/clear.wav")
    check(
        "a real audio clip is still served",
        resp.status_code == 200,
        str(resp.status_code),
    )

    for attack in ("../../etc/passwd", "../../../etc/shadow", "..%2f..%2fetc%2fpasswd"):
        resp = client.get(f"/audio/{attack}")
        check(
            f"audio traversal blocked: {attack}",
            resp.status_code == 404,
            f"status {resp.status_code}",
        )

    check(
        "traversal guard returns None for an escaping path",
        server._safe_clip_path("../../etc/passwd") is None,
    )
    check(
        "traversal guard still allows a real clip",
        server._safe_clip_path("clear.wav") is not None,
    )
    check(
        "traversal guard rejects an absolute path",
        server._safe_clip_path("/etc/passwd") is None,
    )

    # --------------------------------------------------------- voice and tts
    resp = client.post("/api/voice", data=b"")
    check(
        "voice rejects an empty body with 400",
        resp.status_code == 400,
        str(resp.status_code),
    )

    resp = client.post("/api/voice", data=b"x" * 200)
    check(
        "voice without an engine returns 503, not a fake empty 200/500",
        resp.status_code == 503,
        str(resp.status_code),
    )

    resp = client.get("/api/tts?text=hello&lang=en")
    check(
        "tts without an engine reports unavailability",
        resp.status_code in (500, 503),
        str(resp.status_code),
    )

    resp = client.get("/api/tts")
    check(
        "tts without text is a 400",
        resp.status_code == 400,
        str(resp.status_code),
    )

    # ---------------------------------------------- vision steering direction
    # tools/verify_wav.py pins what each clip actually says: left.wav is
    # "Obstacle ahead. Move left." and right.wav is "Obstacle ahead. Move
    # right." So a clip names the direction to MOVE to, never the side the
    # hazard is on. The gateway used to choose the clip by searching the spoken
    # sentence for the words "left" and "right", which was inverted for a hazard
    # to one side: "Chair on your left. Path ahead is clear." matched "left" and
    # played "Move left", telling a blind user to step into the chair.
    vision_ai = None
    try:
        import vision_ai as _vision_ai

        vision_ai = _vision_ai
    except ImportError as exc:
        check("vision_ai imports without numpy/PIL/onnxruntime/cv2", False, str(exc))

    if vision_ai is not None:
        check("vision_ai imports without numpy/PIL/onnxruntime/cv2", True)

        def det(sector: str, norm_h: float = 0.4, rel_w: float = 0.2):
            """One synthetic detection; no model or image needed."""
            return vision_ai.Detection(
                label="chair",
                confidence=0.9,
                box=(0.0, 0.0, 1.0, 1.0),
                cx_norm=0.5,
                norm_h=norm_h,
                rel_w=rel_w,
                sector=sector,
                proximity="near",
            )

        check(
            "a hazard on the LEFT steers the user RIGHT, never into it",
            vision_ai.decide_audio([det("left")]) == "right",
            vision_ai.decide_audio([det("left")]),
        )
        check(
            "a hazard on the RIGHT steers the user LEFT, never into it",
            vision_ai.decide_audio([det("right")]) == "left",
            vision_ai.decide_audio([det("right")]),
        )
        check(
            "something large dead ahead says STOP (stop.wav was unreachable before)",
            vision_ai.decide_audio([det("center", norm_h=0.8)]) == "stop",
            vision_ai.decide_audio([det("center", norm_h=0.8)]),
        )
        check(
            "obstacle ahead with the left flank blocked sends the user right",
            vision_ai.decide_audio([det("center"), det("left")]) == "right",
        )
        check(
            "obstacle ahead with both flanks equally blocked does not invent a side",
            vision_ai.decide_audio([det("center"), det("left"), det("right")]) == "careful",
        )
        check(
            "obstacle ahead with open flanks says proceed carefully",
            vision_ai.decide_audio([det("center")]) == "careful",
        )
        check(
            "both flanks blocked but the path ahead open keeps the user straight",
            vision_ai.decide_audio([det("left"), det("right")]) == "clear",
        )
        check(
            "no detections at all says path clear",
            vision_ai.decide_audio([]) == "clear",
        )
        check(
            "every decision resolves to a clip the gateway can actually serve",
            all(
                server._safe_clip_path(Path(url).name) is not None
                for url in vision_ai.AUDIO_CLIP_FOR.values()
            ),
            str(sorted(vision_ai.AUDIO_CLIP_FOR.items())),
        )

        params = list(inspect.signature(vision_ai.generate_sentence).parameters)
        check(
            "generate_sentence carries no fabricated 320x240 frame size",
            params == ["detections"],
            str(params),
        )
        check(
            "a detection stores its width normalised against the real frame",
            hasattr(vision_ai.Detection(label="x", confidence=0.0, box=(0.0,) * 4,
                                        cx_norm=0.0, norm_h=0.0, rel_w=0.0,
                                        sector="center", proximity="distant"), "rel_w"),
        )
        check(
            "the gateway no longer picks a clip by grepping the sentence",
            'elif "left" in ins_lower' not in (EDGE_DIR / "server.py").read_text(),
        )

    # ------------------------------------------------------------- apk route
    resp = client.get("/download/apk")
    check(
        "apk route answers without a 500 (404 is fine when no APK is present)",
        resp.status_code in (200, 404),
        str(resp.status_code),
    )

    # ------------------------------------------- shared gateway under load
    # A Pi with 1 GB of RAM buffers whole request bodies, has one physical
    # microphone, one assistant conversation history and one shared frame file.
    # None of that was protected, so these checks pin the protections.
    check(
        "the gateway caps how large an upload may be",
        app.config.get("MAX_CONTENT_LENGTH") == server.MAX_UPLOAD_BYTES
        and server.MAX_UPLOAD_BYTES > 0,
        str(app.config.get("MAX_CONTENT_LENGTH")),
    )

    real_limit = app.config["MAX_CONTENT_LENGTH"]
    app.config["MAX_CONTENT_LENGTH"] = 1024
    resp = client.post("/api/voice", data=b"x" * 4096)
    body = resp.get_json(silent=True) or {}
    check(
        "an oversized upload is refused with 413 JSON, not an HTML page",
        resp.status_code == 413
        and body.get("error") == "upload_too_large"
        and body.get("ok") is False,
        f"status {resp.status_code} body {sorted(body)}",
    )
    app.config["MAX_CONTENT_LENGTH"] = real_limit

    # Two uploads at once must publish exactly one of the two payloads. With the
    # old fixed temporary filename both writers shared "latest.jpg.tmp" and could
    # publish a mixture, which detects garbage and then advises a wrong step.
    # NOTE: this is a smoke test, not proof. Losing that race needs the two
    # writes to actually overlap, and at 4 KB they rarely do - re-injecting the
    # old code left this check green. The assertion that really pins the fix is
    # the source check below it.
    payload_a = b"\xff\xd8\xff\xe0" + b"A" * 4000 + b"\xff\xd9"
    payload_b = b"\xff\xd8\xff\xe0" + b"B" * 4000 + b"\xff\xd9"
    torn_rounds = 0
    for _ in range(25):
        workers = [
            threading.Thread(target=server._store_frame, args=(payload_a,)),
            threading.Thread(target=server._store_frame, args=(payload_b,)),
        ]
        for worker in workers:
            worker.start()
        for worker in workers:
            worker.join()
        if server.LATEST_FRAME.read_bytes() not in (payload_a, payload_b):
            torn_rounds += 1
    check(
        "concurrent frame uploads never publish a torn JPEG",
        torn_rounds == 0,
        f"{torn_rounds} of 25 rounds were torn",
    )
    check(
        "no temporary frame files are left behind",
        not list(server.LATEST_FRAME.parent.glob(".latest-*.jpg.tmp")),
        str([f.name for f in server.LATEST_FRAME.parent.glob(".latest-*")]),
    )

    gateway_source = (EDGE_DIR / "server.py").read_text()
    check(
        "the frame temporary file is no longer one fixed name",
        'with_suffix(".jpg.tmp")' not in gateway_source,
    )
    check(
        "the single microphone is behind a mutex",
        "with MIC_LOCK:" in gateway_source,
    )
    check(
        "every stateful assistant turn is behind a mutex",
        gateway_source.count("with ASSISTANT_LOCK:") >= 3,
        str(gateway_source.count("with ASSISTANT_LOCK:")),
    )
    check(
        "the gateway no longer promises the glasses warn independently",
        "still warn you independently" not in gateway_source,
    )

    # ------------------------------------------ long replies stay out of URLs
    # A whole answer percent-encoded into a query string is a multi-kilobyte URL:
    # it gets rejected with 414 and it copies the user's exchange into every
    # access log. Indic scripts roughly triple in size when encoded.
    short_fields = server._tts_fields("Stop.", "en")
    check(
        "a short reply may still be spoken over a GET URL",
        short_fields.get("tts_url") == "/api/tts?text=Stop.&lang=en",
        str(short_fields),
    )
    long_fields = server._tts_fields("obstacle ahead " * 40, "en")
    check(
        "a long reply is not squeezed into a GET query string",
        "tts_url" not in long_fields,
        str(sorted(long_fields)),
    )
    indic_fields = server._tts_fields("\u0930\u0941\u0915\u093F\u090F " * 60, "hi")
    check(
        "a long Hindi reply is kept out of the URL as well",
        "tts_url" not in indic_fields,
        str(sorted(indic_fields)),
    )
    check(
        "every reply is given a POST endpoint to be spoken from",
        long_fields.get("tts_endpoint") == "/api/tts"
        and short_fields.get("tts_endpoint") == "/api/tts"
        and indic_fields.get("tts_endpoint") == "/api/tts",
    )
    check(
        "an offered GET URL is short enough to survive proxies",
        all(
            len(server._tts_fields(text, "en").get("tts_url", "")) < 1500
            for text in ("Stop.", "x" * server.TTS_URL_TEXT_LIMIT)
        ),
    )
    resp = client.post(
        "/api/chat",
        data=json.dumps({"prompt": "hello", "lang": "en"}),
        content_type="application/json",
    )
    body = resp.get_json() or {}
    check(
        "/api/chat advertises the POST speech endpoint",
        body.get("tts_endpoint") == "/api/tts",
        str(sorted(body)),
    )

    # ------------------------------------- no unverifiable safety assurances
    # The offline brain answers "can I walk?" and "is it safe?" from a Pi with no
    # sensors attached and no way to know whether any glasses are switched on,
    # charged or being worn. Two replies used to assert safety anyway: "You are
    # safe and doing great" to anyone who said they were scared or tired, and a
    # promise that the path was actively monitored. Both are now conditional, and
    # these checks keep them that way.
    forbidden_assurances = [
        "You are safe",
        "actively monitored",
        "monitoring your path",
        "आप बिल्कुल सुरक्षित",
    ]
    offline_brain = (EDGE_DIR / "jarvis_voice.py").read_text()
    for phrase in forbidden_assurances:
        check(
            f"the offline brain never asserts {phrase!r}",
            phrase not in offline_brain,
        )
    check(
        "the mobility answer is conditional on the glasses being on",
        "If your glasses are on and charged" in offline_brain,
    )
    check(
        "the mobility answer admits it cannot confirm the connection",
        "cannot confirm your glasses are" in offline_brain,
    )

    # There are three offline brains, not two, and the original check scanned
    # only jarvis_voice.py and assistantBrain.ts. The third - companionState.ts -
    # carried the same forbidden phrases plus an invented battery reading, and
    # nothing looked at it. Every file that can answer a user is listed here, so
    # a fourth brain cannot appear unscanned.
    #
    # "Can answer" is about capability, not about what the deployed web app does
    # today. A cross-file reachability pass finds neither assistantBrain.ts nor
    # companionState.ts reachable from App.tsx: the only caller of
    # AssistantBrain.answer is VisionAiService.askCompanion, which nothing calls.
    # So for those two this scan is preventive - it stops a fabricated assurance
    # being written into a file that is one wiring change away from being spoken
    # - and it is not evidence that either brain currently runs. See Appendix E.
    brains = {
        "Pi gateway brain": EDGE_DIR / "jarvis_voice.py",
        "web brain": REPO_ROOT / "src" / "services" / "assistantBrain.ts",
        "web local-command brain": REPO_ROOT / "src" / "services" / "companionState.ts",
        "Android offline brain": (
            REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
            / "data" / "repository" / "CompanionRepository.kt"
        ),
    }
    battery_admissions = {
        "Pi gateway brain": "I cannot read the glasses battery",
        "web brain": "I cannot read a battery from here",
        "web local-command brain": "I cannot read a battery from here",
        "Android offline brain": "I could not read the battery level",
    }
    for label, path in brains.items():
        assert path.is_file(), f"{label} moved or vanished: {path}"
        text = path.read_text()
        for phrase in forbidden_assurances:
            check(f"the {label} never asserts {phrase!r}", phrase not in text)
        # Asking for a battery level used to be answered with a fixed, confident
        # percentage in all four brains. Only the Android app can read one at all
        # (BatteryManager, for the phone). The glasses have no fuel gauge and no
        # BLE battery characteristic, so nothing here can report their level.
        check(
            f"the {label} does not invent a battery percentage",
            not re.search(r"\d{1,3}\s*(?:percent|प्रतिशत)", text),
        )
        check(
            f"the {label} admits what it cannot measure",
            battery_admissions[label] in text,
        )

    # ------------------------------------------------- Groq proxy (/api/llm)
    # The Android app used to ship a Groq API key inside the APK, stored
    # backwards and reversed at runtime so a secret scanner would not see it.
    # These routes are the replacement: the key lives in the gateway's
    # environment and the phone sends its prompt instead of a credential.
    llm_rules = {str(r) for r in app.url_map.iter_rules()}
    check("the gateway exposes /api/llm for the phone to borrow its key",
          "/api/llm" in llm_rules)
    check("the gateway exposes /api/transcribe",
          "/api/transcribe" in llm_rules)

    saved_key = os.environ.pop("GROQ_API_KEY", None)
    try:
        r = client.post("/api/llm", json={"prompt": "what is ahead of me"})
        check("without a key /api/llm refuses with 503, not a fake reply",
              r.status_code == 503, f"got {r.status_code}")
        body = r.get_json() or {}
        check("the refusal names the missing key",
              body.get("error") == "no_groq_key", str(body)[:80])
        check("the refusal says how to fix it",
              "GROQ_API_KEY" in str(body.get("detail", "")), str(body)[:80])

        # A placeholder is not a key. Both .env.example templates ship "none" and
        # "default" because an empty value breaks the Android build - the Gradle
        # plugin inlines it raw into BuildConfig.java - and the phone filters them
        # in CompanionRepository.buildConfigKey(). The gateway has to filter them
        # too: sent to Groq as a real Bearer token, a placeholder comes back 401
        # and reaches the user as 502 llm_failed, blaming the network for a
        # missing key. Treated as not configured, it gets the honest 503.
        for placeholder in ("none", "default", "NONE"):
            os.environ["GROQ_API_KEY"] = placeholder
            r = client.post("/api/llm", json={"prompt": "what is ahead of me"})
            body = r.get_json() or {}
            check(f"the placeholder GROQ_API_KEY={placeholder!r} is treated as no key",
                  r.status_code == 503 and body.get("error") == "no_groq_key",
                  f"got {r.status_code} {str(body)[:60]}")
            health = client.get("/health").get_json() or {}
            check(f"/health does not report {placeholder!r} as a working proxy",
                  health.get("groq_proxy_active") is False,
                  str(health.get("groq_proxy_active")))
        os.environ.pop("GROQ_API_KEY", None)

        saved_gemini = os.environ.pop("GEMINI_API_KEY", None)
        try:
            os.environ["GEMINI_API_KEY"] = "none"
            health = client.get("/health").get_json() or {}
            check("/health does not report a placeholder Gemini key as active",
                  health.get("gemini_active") is False,
                  str(health.get("gemini_active")))
        finally:
            os.environ.pop("GEMINI_API_KEY", None)
            if saved_gemini is not None:
                os.environ["GEMINI_API_KEY"] = saved_gemini

        r = client.post("/api/llm", json={})
        check("a missing prompt is a 400", r.status_code == 400, f"got {r.status_code}")

        r = client.post("/api/llm", json={"prompt": "x" * 5000})
        check("an over-long prompt is rejected before it is forwarded",
              r.status_code in (400, 413), f"got {r.status_code}")

        # 400 bytes is the handler's own floor, so 100 is rejected on size while
        # 800 clears it and reaches the key check.
        r = client.post("/api/transcribe", data=b"x" * 100)
        check("too-short audio is a 400, whatever the key situation",
              r.status_code == 400, f"got {r.status_code}")

        r = client.post("/api/transcribe", data=b"x" * 800)
        check("usable audio without a key is refused with 503",
              r.status_code == 503, f"got {r.status_code}")

        r = client.post("/api/transcribe", data=b"x" * (13 * 1024 * 1024))
        check("audio above the 12 MB ceiling is a 413",
              r.status_code == 413, f"got {r.status_code}")

        health = client.get("/health").get_json() or {}
        check("/health says plainly that the Groq proxy is not configured",
              health.get("groq_proxy_active") is False, str(health.get("groq_proxy_active")))
        check("/health never prints the key itself",
              "GROQ_API_KEY" not in json.dumps(health))

        # A key IS configured but the library is not installed - the state of a Pi
        # set up without requirements.txt. This used to raise ModuleNotFoundError
        # out of the route, which Flask renders as a 500 carrying a traceback, and
        # no caller can tell that from a crash. `requests` is genuinely absent from
        # this test environment, so this is the real code path, not a simulation.
        os.environ["GROQ_API_KEY"] = "gsk_fake_key_for_test_only_0000000"
        sys.modules.pop("requests", None)
        r = client.post("/api/llm", json={"prompt": "what is ahead of me"})
        body = r.get_json() or {}
        check("a configured gateway missing requests says so instead of crashing",
              r.status_code == 503
              and body.get("error") == "gateway_missing_requests",
              f"got {r.status_code} {str(body)[:60]}")
        check("that refusal names the fix",
              "requirements.txt" in str(body.get("detail", "")), str(body)[:80])
        r = client.post("/api/transcribe", data=b"x" * 800)
        check("the transcription route reports a missing requests the same way",
              r.status_code == 503
              and (r.get_json() or {}).get("error") == "gateway_missing_requests",
              f"got {r.status_code}")
        os.environ.pop("GROQ_API_KEY", None)

        # Now the configured path. `requests` is imported inside the route, so a
        # stand-in module in sys.modules is what it will actually pick up: this
        # exercises the real handler, its payload and its response parsing.
        class _FakeResponse:
            def __init__(self, status_code, payload):
                self.status_code = status_code
                self._payload = payload

            def json(self):
                return self._payload

        class _FakeRequests:
            RequestException = type("RequestException", (Exception,), {})
            sent: ClassVar[dict] = {}

            @classmethod
            def post(cls, url, **kwargs):
                # **kwargs on purpose: naming json= here would shadow the json
                # module that the assertions below use.
                cls.sent = {"url": url,
                            "headers": kwargs.get("headers") or {},
                            "json": kwargs.get("json") or {},
                            "timeout": kwargs.get("timeout")}
                return _FakeResponse(200, {
                    "choices": [{"message": {"role": "assistant", "content": "Path ahead."}}]
                })

        sys.modules["requests"] = _FakeRequests
        os.environ["GROQ_API_KEY"] = "gsk_fake_key_for_test_only_0000000"
        try:
            r = client.post("/api/llm", json={
                "system": "You are BlindSight.",
                "prompt": "what is ahead of me",
                "history": [{"role": "user", "content": "hello"}],
            })
            check("with a key the gateway answers for the phone",
                  r.status_code == 200, f"got {r.status_code}")
            payload = r.get_json() or {}
            content = ((payload.get("choices") or [{}])[0].get("message") or {}).get("content")
            check("the reply keeps the shape the Android parser already reads",
                  content == "Path ahead.", str(payload)[:120])
            check("the reply is marked as proxied", payload.get("proxied") is True)
            check("the key is not echoed back to the caller",
                  "gsk_fake_key_for_test_only_0000000" not in r.get_data(as_text=True))

            sent = _FakeRequests.sent
            check("the key travels only in the Authorization header",
                  sent.get("headers", {}).get("Authorization") ==
                  "Bearer gsk_fake_key_for_test_only_0000000")
            check("the request goes to Groq's chat endpoint",
                  "chat/completions" in sent.get("url", ""))
            check("the phone's system prompt is forwarded",
                  sent.get("json", {}).get("messages", [{}])[0].get("content") ==
                  "You are BlindSight.")
            check("the conversation history is forwarded with it",
                  len(sent.get("json", {}).get("messages", [])) == 3,
                  str(len(sent.get("json", {}).get("messages", []))))
            check("the forwarded call has a timeout, so it cannot hang",
                  isinstance(sent.get("timeout"), float) and sent["timeout"] > 0)

            health = client.get("/health").get_json() or {}
            check("/health reports the proxy as live once a key exists",
                  health.get("groq_proxy_active") is True)

            # A Groq failure must not be dressed up as an answer.
            class _Failing(_FakeRequests):
                @classmethod
                def post(cls, url, **kwargs):
                    return _FakeResponse(500, {})

            sys.modules["requests"] = _Failing
            r = client.post("/api/llm", json={"prompt": "hello"})
            check("an upstream failure comes back as 502, never as a reply",
                  r.status_code == 502, f"got {r.status_code}")
            check("the failure says what happened",
                  (r.get_json() or {}).get("error") == "llm_failed")

            # An empty completion is a real result for transcription: silence.
            class _Empty(_FakeRequests):
                @classmethod
                def post(cls, url, **kwargs):
                    return _FakeResponse(200, {"text": ""})

            sys.modules["requests"] = _Empty
            r = client.post("/api/transcribe", data=b"x" * 800)
            check("silence transcribes to an empty string, not an error",
                  r.status_code == 200 and (r.get_json() or {}).get("empty") is True,
                  f"got {r.status_code}")
        finally:
            sys.modules.pop("requests", None)
    finally:
        if saved_key is not None:
            os.environ["GROQ_API_KEY"] = saved_key
        else:
            os.environ.pop("GROQ_API_KEY", None)

    # ------------------------------------------- Vercel speech function (/api/tts)
    # The Android app speaks through https://blindsightai.vercel.app/api/tts, so
    # this file is the primary voice of the product on a phone. It lives outside
    # edge_server/ and nothing else tested it: its voice map offered Tamil,
    # Telugu, Spanish and French - languages no client can select - while
    # omitting Punjabi, so a lang=pa request was answered by an American English
    # voice reading Gurmukhi text.
    tts_path = REPO_ROOT / "api" / "tts.py"
    tts_module = None
    if tts_path.is_file():
        spec = importlib.util.spec_from_file_location("vercel_tts", tts_path)
        tts_module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(tts_module)
        check("api/tts.py loads without edge_tts installed", True)
    else:
        check("api/tts.py exists", False, str(tts_path))

    if tts_module is not None:
        probe = tts_module.handler.__new__(tts_module.handler)
        shipped = {
            "en": "en-US-AriaNeural",
            "hi": "hi-IN-SwaraNeural",
            "pa": "pa-IN-OjasNeural",
            "bn": "bn-IN-TanishaaNeural",
        }
        for code, voice in shipped.items():
            check(
                f"lang={code} resolves to its own neural voice",
                probe._resolve_voice("", code) == voice,
                probe._resolve_voice("", code),
            )
        check(
            "an unsupported language falls back to English, not to an invented voice",
            probe._resolve_voice("", "ta") == "en-US-AriaNeural"
            and probe._resolve_voice("", "fr") == "en-US-AriaNeural",
        )
        check(
            "an explicit neural voice overrides the language default",
            probe._resolve_voice("pa-IN-OjasNeural", "en") == "pa-IN-OjasNeural",
        )
        check(
            "speech generation is bounded below Vercel's 10 s function limit",
            0 < tts_module.TTS_TIMEOUT_SECONDS < 10.0,
            str(tts_module.TTS_TIMEOUT_SECONDS),
        )
        tts_source = tts_path.read_text()
        check(
            "the health probe reports the engine it actually has",
            "'BlindSight Edge-TTS active' if healthy" in tts_source
            and "if not HAS_EDGE:" in tts_source,
        )
        check(
            "the voice map no longer advertises languages the app does not ship",
            "ta-IN-PallaviNeural" not in tts_source
            and "fr-FR-HenriNeural" not in tts_source,
        )

    # ------------------------------------------------- published update feed
    # The Android app decides whether to offer an update from this file, then
    # downloads apkUrl and hands it to the package installer. So the file has to
    # describe the APK that is actually in the repository, checksum included.
    version_file = REPO_ROOT / "public" / "version.json"
    version_doc = None
    try:
        version_doc = json.loads(version_file.read_text())
        check("public/version.json parses", True)
    except (OSError, ValueError) as exc:
        check("public/version.json parses", False, str(exc))

    if version_doc is not None:
        for key in ("versionCode", "versionName", "apkUrl", "apkBytes", "apkSha256"):
            check(
                f"version.json advertises {key}",
                key in version_doc,
                str(sorted(version_doc)),
            )
        check(
            "versionCode is a positive integer",
            isinstance(version_doc.get("versionCode"), int)
            and version_doc["versionCode"] > 0,
            str(version_doc.get("versionCode")),
        )
        check(
            "apkUrl is the version-neutral download, not a frozen filename",
            version_doc.get("apkUrl")
            == "https://blindsightai.vercel.app/BlindSight.apk",
            str(version_doc.get("apkUrl")),
        )

        # The update feed is only useful if it describes the actual binary.
        # Parse the APK's own v2/v3 signature block rather than trusting the
        # workflow's metadata extraction.
        apk_path = REPO_ROOT / "public" / "BlindSight-testing.apk"
        checker_path = REPO_ROOT / "tools" / "check_apk_update.py"
        checker = None
        if checker_path.is_file():
            checker_spec = importlib.util.spec_from_file_location(
                "check_apk_update", checker_path)
            checker = importlib.util.module_from_spec(checker_spec)
            checker_spec.loader.exec_module(checker)
        if apk_path.is_file() and checker is not None:
            try:
                fingerprints = checker.certificate_fingerprints(apk_path)
            except (OSError, ValueError, struct.error) as exc:
                fingerprints = set()
                check("the published APK's v2/v3 signature can be read", False,
                      str(exc))
            else:
                check("the published APK's v2/v3 signature can be read", True)
            if fingerprints:
                import hashlib as _hashlib
                actual_hash = _hashlib.sha256(apk_path.read_bytes()).hexdigest()
                check("version.json's byte count matches the published APK",
                      apk_path.stat().st_size == int(version_doc.get("apkBytes", 0)),
                      f"{apk_path.stat().st_size} != {version_doc.get('apkBytes')}")
                check("version.json's checksum matches the published APK",
                      actual_hash == str(version_doc.get("apkSha256", "")).lower())
                expected_signer = checker.normalise_fingerprint(
                    str(version_doc.get("apkSigningSha256", "")))
                check("version.json's signer matches the published APK",
                      bool(expected_signer) and expected_signer in fingerprints,
                      expected_signer or "missing fingerprint")
        check("a signing fingerprint is normalised or rejected, never guessed",
              checker.normalise_fingerprint("aa:bb") == ""
              if checker is not None else True)

        apk_file = REPO_ROOT / "public" / "BlindSight-testing.apk"
        if apk_file.is_file():
            real_bytes = apk_file.stat().st_size
            digest = hashlib.sha256()
            with apk_file.open("rb") as handle:
                for chunk in iter(lambda: handle.read(1 << 20), b""):
                    digest.update(chunk)
            check(
                "advertised apkBytes is the size of the APK in the repo",
                version_doc.get("apkBytes") == real_bytes,
                f"advertised {version_doc.get('apkBytes')} real {real_bytes}",
            )
            check(
                "an APK is published with a checksum the app can verify",
                bool(str(version_doc.get("apkSha256", "")).strip()),
            )
            check(
                "advertised apkSha256 matches the APK the updater downloads",
                str(version_doc.get("apkSha256", "")).lower() == digest.hexdigest(),
                f"advertised {version_doc.get('apkSha256')} real {digest.hexdigest()}",
            )
            # BuildConfig is a public part of the APK. A provider key placed in
            # .env would be compiled into it, so inspect the actual shipped bytes
            # rather than relying on the source scanner, which skips binaries.
            key_patterns = (
                re.compile(rb"AIza[0-9A-Za-z_-]{30,}"),
                re.compile(rb"gsk_[A-Za-z0-9_-]{20,}"),
                re.compile(rb"AQ\.[A-Za-z0-9_-]{40,}"),
            )
            key_hits = 0
            with zipfile.ZipFile(apk_file) as archive:
                for member in archive.namelist():
                    data = archive.read(member)
                    key_hits += sum(len(pattern.findall(data))
                                    for pattern in key_patterns)
            check("the published APK contains no provider API key",
                  key_hits == 0, f"{key_hits} key-like value(s) in the APK")

    # -------------------------------------------- BuildConfig key placeholders
    # The secrets Gradle plugin inlines .env values RAW into BuildConfig.java, so
    # an empty value generates `public static final String X = ;` and the `apk`
    # job fails in javac with "illegal start of expression" - four minutes of
    # Gradle to discover something a text check settles instantly. Emptying the
    # Gemini placeholders did exactly that.
    env_example = REPO_ROOT / ".env.example"
    check(".env.example exists", env_example.is_file())
    if env_example.is_file():
        entries = []
        for line in env_example.read_text().splitlines():
            text = line.strip()
            if not text or text.startswith("#") or "=" not in text:
                continue
            key, _, value = text.partition("=")
            entries.append((key.strip(), value.strip()))
        check(".env.example declares the keys the app reads",
              any(k == "GROQ_API_KEY" for k, _ in entries)
              and any(k == "GEMINI_API_KEY" for k, _ in entries))
        for key, value in entries:
            check(
                f".env.example gives {key} a value javac can compile",
                value != "",
                "an empty value becomes `= ;` in BuildConfig.java",
            )
        # Two of the ten variables this file used to list advertised security the
        # gateway does not have: BLINDSIGHT_API_TOKEN and BLINDSIGHT_CHAT_RATE_LIMIT.
        # No route checked a token and nothing counted requests, so setting either
        # changed nothing while looking like protection. A third,
        # BLINDSIGHT_MODEL_PATH=default, was worse than inert - vision_ai uses the
        # value as a literal path and silently disables detection when it is absent.
        root_keys = {k for k, _ in entries}
        check("no template promises authentication the gateway does not implement",
              not root_keys & {"BLINDSIGHT_API_TOKEN", "BLINDSIGHT_CHAT_RATE_LIMIT"},
              f"phantom security knobs: {sorted(root_keys)}")

    # The gateway has its own template, because jarvis_voice.py loads
    # edge_server/.env first and the root .env second, and because the root file is
    # what the Gradle plugin inlines into BuildConfig.java.
    gateway_env = EDGE_DIR / ".env.example"
    check("the gateway template QUICKSTART tells you to copy actually exists",
          gateway_env.is_file())
    if gateway_env.is_file():
        gateway_source = "\n".join(
            p.read_text() for p in sorted(EDGE_DIR.glob("*.py")))
        phantom = []
        for line in gateway_env.read_text().splitlines():
            text = line.strip()
            if not text or text.startswith("#") or "=" not in text:
                continue
            key = text.partition("=")[0].strip()
            # Read means the gateway looks the name up in its environment.
            if not re.search(rf"""getenv\(\s*["']{re.escape(key)}["']"""
                             rf"""|environ(?:\.get)?[\[(]\s*["']{re.escape(key)}["']"""
                             rf"""|_configured_key\(\s*["']{re.escape(key)}["']""",
                             gateway_source):
                phantom.append(key)
        check("every gateway variable in the template is read by the gateway",
              not phantom, f"documented but never read: {phantom}")
        # Active entries only. Both templates name the phantom knobs in prose to
        # explain why they are gone, so a substring test would fail on the very
        # comment that documents the fix - the same trap as a secret scanner
        # reporting its own fixtures.
        gateway_keys = set()
        for line in gateway_env.read_text().splitlines():
            text = line.strip()
            if text and not text.startswith("#") and "=" in text:
                gateway_keys.add(text.partition("=")[0].strip())
        # These two were phantom once - documented and read by nothing - so the
        # check was a flat ban. They are implemented now, in
        # enforce_access_policy(), so the check runs in both directions instead:
        # the template may list them only while the server enforces them, and while
        # the server enforces them the template must document them. Deleting the
        # implementation later therefore fails here rather than silently returning
        # the gateway to advertising protection it does not have.
        server_source = (EDGE_DIR / "server.py").read_text()
        security_knobs = {
            "BLINDSIGHT_API_TOKEN": "enforce_access_policy",
            "BLINDSIGHT_CHAT_RATE_LIMIT": "_rate_limit_per_minute",
        }
        for knob, implementation in security_knobs.items():
            implemented = implementation in server_source and knob in server_source
            documented = knob in gateway_keys
            check(f"{knob} is documented exactly while it is implemented",
                  implemented == documented,
                  f"implemented={implemented} documented={documented} - a knob "
                  "listed without being enforced is the phantom bug returning, and "
                  "one enforced without being listed is undiscoverable")

    # .env is only read at all if python-dotenv is installed: jarvis_voice.py wraps
    # the import in "except ImportError: pass", so a Pi built from requirements.txt
    # without it loads no .env, starts with no key, and answers 503 no_groq_key
    # while looking correctly installed and configured.
    gateway_requirements = EDGE_DIR / "requirements.txt"
    assert gateway_requirements.is_file(), "edge_server/requirements.txt is missing"
    check("python-dotenv is a declared dependency, so .env is actually loaded",
          "python-dotenv" in gateway_requirements.read_text())

    # Any .env.example path a guide tells you to copy must exist. QUICKSTART.md
    # sent you to edge_server/.env.example for years before that file was written.
    for guide in ("QUICKSTART.md", "README.md"):
        guide_path = REPO_ROOT / guide
        if not guide_path.is_file():
            continue
        for mentioned in set(re.findall(r"[\w./-]*\.env\.example",
                                        guide_path.read_text())):
            check(f"{guide} points at a .env.example that exists",
                  (REPO_ROOT / mentioned.strip("./")).is_file(),
                  f"{mentioned} is not in the repository")

    repo_kt = (REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
               / "data" / "repository" / "CompanionRepository.kt")
    if repo_kt.is_file():
        kotlin = repo_kt.read_text()
        # A placeholder is not a credential. Without this filter the app happily
        # sends the literal string "default" as a Bearer token.
        check("a placeholder BuildConfig value is filtered, not used as a key",
              "buildConfigKey" in kotlin
              and '"none"' in kotlin and '"default"' in kotlin)
        # Two real keys were once hardcoded here as backwards literals reversed
        # at runtime. tools/check_secrets.py scans the whole tree for them; this
        # pins the shape of the mistake in the one file it happened in.
        check("no hardcoded key getter survives in the repository class",
              not re.search(r"\bprivate fun default[A-Za-z]*Key\(", kotlin))
        check("nothing in the app reverses a string literal into a credential",
              '".reversed()' not in kotlin)

    # ------------------------------------- the gateway token reaches the phone
    # Enabling BLINDSIGHT_API_TOKEN used to silently drop the phone to its offline
    # answers: the repository could store a token and the one gateway call site
    # would send it, but no screen could set it. These pin the whole path, because
    # a field that exists and is never rendered is the defect being replaced.
    app_java = REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
    repo_file = app_java / "data" / "repository" / "CompanionRepository.kt"
    settings_dialog = app_java / "ui" / "components" / "SettingsDialog.kt"
    screen = app_java / "ui" / "BlindSightScreen.kt"
    view_model = app_java / "ui" / "BlindSightViewModel.kt"
    for label, path in (("CompanionRepository.kt", repo_file),
                        ("SettingsDialog.kt", settings_dialog),
                        ("BlindSightScreen.kt", screen),
                        ("BlindSightViewModel.kt", view_model)):
        assert path.is_file(), f"{label} is missing - gateway token checks cannot run"
    kotlin = repo_file.read_text()
    dialog_text = settings_dialog.read_text()
    screen_text = screen.read_text()
    view_model_text = view_model.read_text()

    # The gateway token is a credential too. It may be attached only where the base
    # URL is the configured gateway: two other call sites post straight to
    # api.groq.com, and the frame fetch scans arbitrary LAN hosts, which would hand
    # the token to a third party.
    check("the gateway token is attached at the gateway choke point only",
          kotlin.count("Bearer $" + "gatewayToken") == 1,
          "the token must not reach api.groq.com or a scanned LAN host")
    check("the gateway token is never passed to a log call",
          re.search(r"Log\.[diwev]\([^\n]*gatewayToken", kotlin) is None,
          "logcat is readable by anyone with the device")
    check("the repository filters placeholder tokens, not just an empty one",
          "placeholders" in kotlin and '"none"' in kotlin
          and '"default"' in kotlin)

    check("the settings screen declares the gateway token inputs",
          "onGatewayTokenChange: (String) -> Unit = {}" in dialog_text
          and "gatewayTokenConfigured: Boolean = false" in dialog_text)
    check("the settings screen renders a gateway token field",
          "onGatewayTokenChange" in dialog_text and "Gateway token" in dialog_text)
    check("the gateway token field is masked unless the user reveals it",
          "PasswordVisualTransformation" in dialog_text
          and "showGatewayToken" in dialog_text)
    check("the token field does not keep the secret after saving",
          'gatewayTokenInput = ""' in dialog_text)
    check("the settings screen is wired to the ViewModel",
          "onGatewayTokenChange = { viewModel.setGatewayToken(it) }" in screen_text
          and "gatewayTokenConfigured = uiState.gatewayTokenConfigured"
          in screen_text)
    check("the ViewModel saves the token through the repository",
          "repository.setGatewayToken(token)" in view_model_text)
    # The secret must not become observable state: a copied data class or a debug
    # print would expose it. Only a boolean belongs in UiState.
    ui_state = re.search(r"data class UiState\((.*?)\n\)", view_model_text,
                         re.DOTALL)
    check("the UiState declaration was found",
          ui_state is not None, "the check cannot be allowed to go vacuous")
    check("only whether a token exists enters UiState, never the token",
          ui_state is not None
          and "gatewayTokenConfigured" in ui_state.group(1)
          and not re.search(r"\bval gatewayToken: String", ui_state.group(1)),
          "a secret in a state flow is one observer away from a log")

    # The docs must not go on telling users the phone cannot take a token now that
    # it can. That warning is what made the feature unusable in practice: people
    # followed it and left the gateway open.
    env_example = EDGE_DIR / ".env.example"
    assert env_example.is_file(), "edge_server/.env.example is missing"
    env_text = env_example.read_text()
    check("the gateway env example no longer says the phone cannot take a token",
          "no settings field" not in env_text
          and "Do not enable this" not in env_text)
    check("the gateway env example tells you where to enter the token",
          "Gateway token" in env_text)
    check("the gateway env example tells you to generate one",
          "secrets.token_urlsafe" in env_text)

    # ----------------------------------------------- Android microphone contract
    # The microphone failures were in the phone path: a keyless tap-to-speak
    # stopped before the gateway route, AudioRecord was opened while Android's
    # recognizer still owned the mic, and callbacks from old sessions restarted
    # the recognizer in a loop. These source checks keep those regressions out
    # of the APK even on a runner that cannot install the Android SDK.
    speech_helper_file = app_java / "service" / "SpeechRecognizerHelper.kt"
    recorder_file = app_java / "service" / "DirectAudioRecorder.kt"
    assert speech_helper_file.is_file(), "SpeechRecognizerHelper.kt is missing"
    assert recorder_file.is_file(), "DirectAudioRecorder.kt is missing"
    helper_text = speech_helper_file.read_text()
    recorder_text = recorder_file.read_text()

    keyless_gateway_return = (
        "// The normal phone path: no provider credential is stored on device.\n"
        "        transcribeWithGateway(wavBytes, lang)"
    )
    check("a keyless phone transcribes through the gateway route",
          "/api/transcribe" in kotlin and keyless_gateway_return in kotlin)
    transcribe_body = kotlin[
        kotlin.index("    suspend fun transcribeSpeech("):
        kotlin.index("    // --- Google Gemini Multimodal Vision API ---")
    ]
    check("transcription no longer stops at a missing Groq key",
          "if (apiKey.isBlank())" not in transcribe_body
          and not re.search(r"apiKey\.isBlank\(\)\s*\|\|\s*wavBytes\.size\s*<\s*400",
                            transcribe_body))
    check("transcription reports service success separately from empty words",
          "serviceSucceeded" in kotlin and "speech-to-text is unavailable" in view_model_text)
    check("the app does not blame the user for a transcription outage",
          "I didn't hear anything" in view_model_text
          and "I recorded your voice, but speech-to-text is unavailable" in view_model_text)
    check("tap-to-speak prefers the platform recognizer that needs no key",
          "startSystemCommandCapture()" in view_model_text
          and "SpeechRecognizer.isRecognitionAvailable" in helper_text)
    check("a tap reuses an active recognizer instead of restarting it",
          "forceRestart = false" in view_model_text)
    check("a system-recognizer command cannot listen forever",
          "private fun startSystemCommandCapture()" in view_model_text
          and "private fun armSystemCommandTimeout()" in view_model_text
          and "generation != systemCommandGeneration" in view_model_text
          and "delay(15000L)" in view_model_text)
    start_system = re.search(
        r"private fun startSystemCommandCapture\(\) \{.*?(?=private fun armSystemCommandTimeout)",
        view_model_text, re.DOTALL)
    check("every tap-started system command arms its timeout",
          start_system is not None
          and "armSystemCommandTimeout()" in start_system.group(0),
          "a timeout helper that is never called does not stop the microphone")
    check("a command timeout stops listening until the next tap",
          "private fun finishCommandCapture()" in view_model_text
          and "generation != systemCommandGeneration" in view_model_text
          and "resumeListening(" not in view_model_text)
    check("AudioRecord starts only after recognizer release",
          "helper.pauseListening { beginDirectRecording(generation) }" in view_model_text
          and "completePendingPauses()" in helper_text)
    end_of_speech = re.search(
        r"override fun onEndOfSpeech\(\) \{.*?(?=override fun onError)",
        helper_text, re.DOTALL)
    check("end-of-speech does not open the recorder while results are pending",
          end_of_speech is not None
          and "completePendingPauses()" not in end_of_speech.group(0))
    check("a pause after end-of-speech still waits for the final result",
          "awaitingFinalResult = true" in helper_text
          and "val needsReleaseWait = isListening || recognitionSessionActive ||\n"
              "                stopInProgress || awaitingFinalResult" in helper_text)
    check("the recognizer is tap-only, not a continuous listener",
          "isContinuousMode" not in helper_text
          and "resumeListening" not in helper_text
          and "scheduleRestart" not in helper_text
          and "scheduleRecoveryRestart" not in helper_text,
          "the app must never re-arm the microphone without an explicit tap")
    check("the recognizer handoff has a timeout, not a permanent wait",
          "armPauseTimeout()" in helper_text and "pauseTimeoutRunnable" in helper_text)
    on_results = re.search(
        r"override fun onResults\(results: Bundle\?\) \{.*?(?=override fun onPartialResults)",
        helper_text, re.DOTALL)
    on_error = re.search(
        r"override fun onError\(error: Int\) \{.*?(?=override fun onResults)",
        helper_text, re.DOTALL)
    check("a recognizer error never restarts the microphone by itself",
          on_error is not None
          and "startListening(" not in on_error.group(0)
          and "resumeListening(" not in on_error.group(0)
          and "onError(" in on_error.group(0))
    check("a completed recognition never starts another one by itself",
          on_results is not None
          and "onResult(bestText)" in on_results.group(0)
          and "startListening" not in on_results.group(0)
          and "resumeListening" not in on_results.group(0))
    check("stale callbacks cannot reset a newer microphone session",
          "sessionGeneration" in helper_text
          and "generation == sessionGeneration" in helper_text)
    check("repeated recognizer failures stop instead of restarting forever",
          "private fun handleClientError()" in helper_text
          and "waiting for the next tap" in helper_text
          and "onError(" in helper_text)
    check("stopping a system-recognizer command still delivers the words",
          "fun finishListening()" in helper_text
          and "beginCommandFinish()" in view_model_text)
    check("the recognizer does not mute the device to hide its own chime",
          "adjustStreamVolume" not in helper_text)
    check("a recorder read failure cannot leave the UI listening forever",
          "AudioRecord read failed" in recorder_text
          and "onSilenceDetected?.invoke()" in recorder_text)

    # --------------------------------------------- APK signing-key compatibility
    # CI used to regenerate its debug keystore on every run, so no published APK
    # could install over another. The workflow now restores a stable key and
    # version.json carries the certificate fingerprint so the app can refuse a
    # mismatched build before downloading 23 MB.
    if version_doc is not None:
        published = str(version_doc.get("apkSigningSha256", "")).strip()
        if published:
            compact = published.replace(":", "")
            check(
                "a published signing fingerprint is 64 hex digits, so the app can compare it",
                len(compact) == 64 and all(c in "0123456789abcdefABCDEF" for c in compact),
                published[:48],
            )
        else:
            # Absent is legitimate - keytool may not read the scheme - and the app
            # falls back to its post-download check. What is not legitimate is a
            # malformed value, which the check above would have caught.
            check("an absent signing fingerprint is left absent, not filled in",
                  "apkSigningSha256" not in version_doc or published == "")

    # The publisher must refuse to write a fingerprint it cannot validate: a wrong
    # value makes the app refuse an update that would have installed.
    version_writer = REPO_ROOT / "tools" / "write_version_json.py"
    check("the version publisher exists", version_writer.is_file())
    if version_writer.is_file():
        writer_spec = importlib.util.spec_from_file_location("version_writer", version_writer)
        writer = importlib.util.module_from_spec(writer_spec)
        writer_spec.loader.exec_module(writer)

        base = {"version_code": 1, "version_name": "1.0", "notes": "n",
                "apk_bytes": 1, "apk_url": "u", "commit": "c"}
        with_fingerprint = writer.build_payload(
            apk_signing_sha256="aa:bb:cc", **base)
        check("a malformed fingerprint is never published as-is",
              with_fingerprint.get("apkSigningSha256", "aa:bb:cc") != "aa:bb:cc"
              or "apkSigningSha256" not in with_fingerprint)
        without = writer.build_payload(**base)
        check("an unknown fingerprint omits the field entirely",
              "apkSigningSha256" not in without)
        good = "28:4A:2C:89:" + ":".join(["AB"] * 28)
        normalised = writer.build_payload(apk_signing_sha256=good, **base)
        check("a valid fingerprint is published",
              normalised.get("apkSigningSha256", "") != "", str(normalised)[:60])

        # Now run the workflow's OWN extraction, not a copy of it. That step only
        # executes on main, so a bug in it is invisible until an APK ships without
        # the field - which has now happened twice. The first was awk -F': *'
        # splitting on every colon. The second was the tool itself: keytool
        # -printcert -jarfile reads v1 (JAR) signatures only, and a debug build at
        # minSdk 26 is signed v2/v3 only, so on a real runner it printed "Not a
        # signed jar file". Both rounds of tests passed anyway, because every
        # fixture was keytool-shaped. A synthetic fixture proves the parser works on
        # the output you imagined, not on the output the tool produces.
        #
        # So this drives the shipped lines end to end: it builds a fake ANDROID_HOME
        # containing build-tools/<ver>/apksigner, which exercises the workflow's own
        # discovery glob and version sort rather than a path handed to it.
        workflow = REPO_ROOT / ".github" / "workflows" / "android.yml"
        assert workflow.is_file(), "android.yml is missing"
        workflow_text = workflow.read_text()
        pairs = [f"{i:02X}" for i in range(32)]
        colon_hex = ":".join(pairs)
        bare_hex = "".join(pairs).lower()

        # Realistic apksigner output. Every other digest line is a decoy: SHA-1 and
        # MD5 sit on similarly named lines, and the "Verified using ... scheme"
        # lines contain the word SHA too.
        apksigner_fixture = (
            "Verifies\n"
            "Verified using v1 scheme (JAR signing): false\n"
            "Verified using v2 scheme (APK Signature Scheme v2): true\n"
            "Verified using v3 scheme (APK Signature Scheme v3): false\n"
            "Number of signers: 1\n"
            "Signer #1 certificate DN: CN=Android Debug, O=Android, C=US\n"
            # The label is "V2 Signer:" on build-tools 37.0.0, which is what the
            # runner image ships; older build-tools print "Signer #1". The prefix is
            # the thing that changed between them and silently broke this extraction
            # once already, so the fixture carries the format that actually failed.
            f"V2 Signer: certificate SHA-256 digest: {bare_hex}\n"
            f"Signer #1 certificate SHA-1 digest: {''.join(pairs[:20]).lower()}\n"
            f"Signer #1 certificate MD5 digest: {''.join(pairs[:16]).lower()}\n"
        )
        # Realistic keytool output, for the fallback path - and it carries a
        # DIFFERENT digest on purpose. If both stubs returned the same fingerprint,
        # a silently failing apksigner discovery would fall through to keytool and
        # still produce the expected value, so the test would pass without apksigner
        # ever running. Disagreeing stubs are what make "apksigner was used" and
        # "apksigner failed but keytool saved it" distinguishable.
        fallback_pairs = [f"{(i + 128) % 256:02X}" for i in range(32)]
        fallback_hex = ":".join(fallback_pairs)
        # Same output, older build-tools label. Both must keep working: the runner
        # image decides which apksigner the workflow finds, and that is not pinned.
        legacy_apksigner_fixture = apksigner_fixture.replace(
            "V2 Signer: certificate", "Signer #1 certificate")

        keytool_fixture = (
            "Certificate fingerprints:\n"
            f"\t SHA1: {':'.join(p[:2] for p in fallback_pairs[:20])}\n"
            f"\t SHA256: {fallback_hex}\n"
            "Signature algorithm name: SHA256withRSA\n"
        )
        assert fallback_hex != colon_hex, "the two stubs must disagree"

        region_start = workflow_text.index('APKSIGNER="$(ls')
        region_end = workflow_text.index('if [ -n "$SIGNING" ]; then', region_start)
        region = workflow_text[region_start:region_end]
        check("the workflow discovers apksigner before falling back to keytool",
              region.index("apksigner") < region.index("keytool"),
              "apksigner reads v2/v3 signatures; keytool cannot")

        def run_extraction(apksigner_present: bool, fixture=None) -> str:
            """Run the shipped lines with stubbed tools and return $SIGNING."""
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                fake_home = root / "android-home"
                bin_dir = root / "bin"
                bin_dir.mkdir()
                env = dict(os.environ)
                if apksigner_present:
                    # Two versions, so the glob and the `sort -V | tail -1` that
                    # picks the newest are both exercised rather than assumed.
                    for version in ("34.0.0", "36.0.0"):
                        tool_dir = fake_home / "build-tools" / version
                        tool_dir.mkdir(parents=True)
                        stub = tool_dir / "apksigner"
                        stub.write_text('#!/bin/sh\nprintf "%s" "$APKSIGNER_FIXTURE"\n')
                        stub.chmod(0o755)
                    env["APKSIGNER_FIXTURE"] = fixture or apksigner_fixture
                else:
                    (fake_home / "build-tools").mkdir(parents=True)
                stub = bin_dir / "keytool"
                stub.write_text('#!/bin/sh\nprintf "%s" "$KEYTOOL_FIXTURE"\n')
                stub.chmod(0o755)
                env["KEYTOOL_FIXTURE"] = keytool_fixture
                env["ANDROID_HOME"] = str(fake_home)
                env["PATH"] = f"{bin_dir}{os.pathsep}{env.get('PATH', '')}"
                # check=False on purpose: whatever the pipeline printed is the
                # evidence, and raising here would hide a malformed extraction
                # behind a Python traceback instead of reporting it as a failure.
                result = subprocess.run(
                    ["bash", "-c", region + '\nprintf "%s" "$SIGNING"'],
                    capture_output=True, text=True, env=env, timeout=60,
                    check=False,
                )
                if result.returncode != 0:
                    return f"<exit {result.returncode}: {result.stderr.strip()[:120]}>"
                return result.stdout.strip()

        found = run_extraction(True)
        check("the shipped apksigner pipeline yields a usable fingerprint",
              writer.normalise_fingerprint(found) == colon_hex,
              f"extracted {found!r}")
        check("with build-tools present the fingerprint came from apksigner, "
              "not from the keytool fallback",
              writer.normalise_fingerprint(found)
              != writer.normalise_fingerprint(fallback_hex),
              f"extracted {found!r}, which is the keytool stub's value - so "
              "discovery of apksigner failed and the test would not have noticed")

        legacy = run_extraction(True, legacy_apksigner_fixture)
        check("apksigner's older 'Signer #1' output format is still accepted",
              writer.normalise_fingerprint(legacy) == colon_hex,
              f"extracted {legacy!r} - the runner image picks the apksigner "
              "version, so both labels must work")

        fallback = run_extraction(False)
        check("with no apksigner the workflow falls back to keytool",
              writer.normalise_fingerprint(fallback) == fallback_hex,
              f"extracted {fallback!r}")

        # Both tools print a fingerprint in a different shape - apksigner as 64 bare
        # lowercase hex, keytool as 32 colon-separated uppercase pairs - and the
        # published field has to be identical whichever produced it, or the app
        # compares against a value that depends on how CI happened to read it.
        check("both formats normalise to the same published fingerprint",
              writer.normalise_fingerprint(bare_hex)
              == writer.normalise_fingerprint(colon_hex) == colon_hex)
        check("a fingerprint one hex digit short is still rejected, not padded",
              writer.normalise_fingerprint(bare_hex[:-1]) == "")
        # Anchor on the warning TAGS, not on the word "apksigner" - that word
        # appears throughout this file, so a check that merely looked for it passed
        # with the whole diagnostic block deleted. These warnings are what made
        # "Not a signed jar file" visible in the runner annotations instead of
        # invisible behind a silently omitted field.
        check("extraction failure still reports what apksigner said",
              "::warning::apksigner" in workflow_text)
        check("extraction failure still reports what keytool said",
              "::warning::keytool output was" in workflow_text)
        check("a missing apksigner is named as a discovery problem, not silence",
              "apksigner not found under" in workflow_text)

    update_helper = (REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
                     / "service" / "AppUpdateHelper.kt")
    if update_helper.is_file():
        helper = update_helper.read_text()
        check("the updater reads the published fingerprint",
              'optString("apkSigningSha256"' in helper)
        check("the updater normalises before comparing, so colon case cannot fool it",
              "normaliseFingerprint" in helper)
        check("an unreadable certificate is not treated as a conflict",
              "published.isNotEmpty() && mine.isNotEmpty()" in helper)
        check("a signing conflict is reported separately from a network failure",
              "onIncompatible" in helper)
        check("the refusal tells the user what to do instead",
              "uninstall BlindSight first" in helper)

    view_model = (REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
                  / "ui" / "BlindSightViewModel.kt")
    if view_model.is_file():
        view_model_text = view_model.read_text()
        check("the app speaks the signing conflict instead of blaming the network",
              "onIncompatible" in view_model_text
              and "signed with a different key" in view_model_text)
        check("the signing conflict is not announced on every launch",
              "if (!silent)" in view_model_text)

    # ------------------------------------------------- web app: honest failures
    # The deployed web app has no AI key, and cannot get one: nothing in src calls
    # the key setters, there is no key field in the UI, and Vercel has no
    # VITE_GROQ_API_KEY (which would be inlined into the public bundle - the exact
    # exposure removed from the Android app). So describeScene and queryGroqDirect
    # return null on every request. handleQuery used to answer "Sorry, I'm not
    # clear. Can you speak again?", blaming the user for an unavailable service -
    # the same shape as blaming the network for a signature mismatch.
    app_tsx = REPO_ROOT / "src" / "App.tsx"
    vision_ai = REPO_ROOT / "src" / "services" / "visionAi.ts"
    audio_service = REPO_ROOT / "src" / "services" / "audioService.ts"
    for label, path in (("App.tsx", app_tsx), ("visionAi.ts", vision_ai),
                        ("audioService.ts", audio_service)):
        assert path.is_file(), f"{label} is missing - web honesty checks cannot run"
    app_text = app_tsx.read_text()
    vision_text = vision_ai.read_text()
    audio_text = audio_service.read_text()

    check("an unavailable AI service is never reported as unclear speech",
          "not clear. Can you speak again" not in app_text)
    check("the app distinguishes a missing key from a failed request",
          "keyAvailability" in vision_text and "keyAvailability()" in app_text)
    check("a missing key is reported as nothing having been sent",
          "no AI key set" in app_text and "Nothing was sent anywhere" in app_text)
    check("a thrown request reports the request failing, not the user mumbling",
          "could not be sent" in app_text)
    check("the failure reply is spoken in the user's language, not forced English",
          re.search(r"fallbackMsg,\s*\n\s*detectedLang,", app_text) is not None)

    # ------------------------------------------- web app <-> Raspberry Pi gateway
    # The web app polled the Pi for /api/health and camera frames but never asked it
    # a question, so "Double-tap: Describe" could not work in any deployed build:
    # both direct paths return null on their first line without a key, and the
    # deployed bundle has none. /api/chat is the route built for this - it accepts
    # an image and the gateway holds the credential.
    edge_modal = REPO_ROOT / "src" / "components" / "EdgeCameraModal.tsx"
    assert edge_modal.is_file(), "EdgeCameraModal.tsx is missing"
    modal_text = edge_modal.read_text()

    check("the web app asks the gateway to answer, using the image-capable route",
          "/api/chat" in vision_text)
    check("web scene description uses the gateway's reply-shaped route",
          # /api/chat returns {reply, image_attached}; /api/llm is the phone's
          # model-shaped route and now accepts an image too. The browser keeps
          # the route whose response it can verify, not a route by habit.
          "queryGateway" in vision_text
          and not re.search(r"queryGateway[\s\S]{0,600}?/api/llm", vision_text))
    check("App.tsx reaches the gateway through the service, not by hand",
          "queryText" in app_text or "describeScene" in app_text)
    # Qualified on purpose: App.tsx mentions queryGroqDirect in a comment explaining
    # why the gateway path exists, and an unqualified ban would fail on the sentence
    # that documents the fix.
    check("no App.tsx call site bypasses the gateway for a plain question",
          "VisionAiService.queryGroqDirect" not in app_text,
          "a direct Groq call returns null on its first line without a key")

    # The address has to be the one the user saved in the camera modal, so the two
    # files must agree on the storage key. They are unrelated modules with nothing
    # else tying them together.
    modal_key = re.search(r"URL_KEY\s*=\s*'([^']+)'", modal_text)
    assert modal_key, "EdgeCameraModal no longer declares URL_KEY"
    service_key = re.search(r"EDGE_URL_KEY\s*=\s*'([^']+)'", vision_text)
    check("the AI client reads the gateway address the camera modal saves",
          service_key is not None and service_key.group(1) == modal_key.group(1),
          f"modal uses '{modal_key.group(1)}', "
          f"visionAi uses '{service_key.group(1) if service_key else None}'")

    modal_default = re.search(r"DEFAULT_URL\s*=\s*'([^']+)'", modal_text)
    if modal_default:
        guessed = modal_default.group(1)
        check("the AI path has no hardcoded LAN address to fall back on",
              guessed not in vision_text,
              f"{guessed} is a guess; posting a question and a camera frame to an "
              "address nobody configured sends them to whatever answers on the LAN")

    # An HTTPS page may not call an HTTP origin. That is the state of the hosted
    # app against a home Pi, and retrying can never fix it, so the wording has to
    # say so rather than ask for another attempt.
    # Both halves of the comparison are pinned, and in this order, because a
    # substring test cannot see an inverted one: swapping 'https:' for 'http:' here
    # leaves every word present while making the block fire on exactly the wrong
    # case. This mutation was tried and the loose version passed it.
    check("an HTTPS page against an HTTP gateway is detected as blocked",
          re.search(r"location\.protocol\s*===\s*'https:'[\s\S]{0,160}?"
                    r"startsWith\('http://'\)", vision_text) is not None,
          "the mixed-content predicate is missing or inverted")
    check("that blocked state is reported distinctly rather than as a failure",
          "'blocked'" in vision_text)
    check("the blocked case tells the user retrying cannot help",
          "browser blocks the request" in app_text)

    # The safety-critical one. /api/chat answers 200 with a reply even when it had
    # no frame to look at, and reports that in image_attached. Speaking such a
    # reply would describe a scene nobody examined.
    check("a reply the gateway produced without looking is refused, not spoken",
          "image_attached" in vision_text and "answered-without-looking" in vision_text)
    check("the refusal says it will not describe the path ahead",
          "will not describe the path ahead" in app_text)
    check("the gateway's own ok:false is treated as a fault, not an answer",
          "gateway-engine-missing" in vision_text)
    check("a 503 no_groq_key from the gateway is explained as the gateway's key",
          "no_groq_key" in vision_text and "GROQ_API_KEY" in app_text)

    # Every outcome the service can report must either be explained in App.tsx or be
    # listed here as deliberately sharing wording. Iterating the declared union is
    # what makes this survive a future rename: adding an outcome without a message
    # fails, and renaming one breaks the subset test below rather than silently
    # dropping coverage.
    union = re.search(r"export type GatewayOutcome\s*=\s*([^;]+);", vision_text,
                      re.DOTALL)
    assert union, "GatewayOutcome union not found in visionAi.ts"
    outcomes = set(re.findall(r"'([a-z][a-z-]*)'", union.group(1)))
    explained = {"blocked", "answered-without-looking", "gateway-has-no-key",
                 "gateway-engine-missing", "unreachable", "gateway-declined",
                 "auth-failed", "rate-limited"}
    # These four share wording on purpose: 'not-tried' and 'ok' are not failures,
    # 'unset' is covered by the missing-key branch, and 'empty' by the generic one.
    shared = {"not-tried", "ok", "unset", "empty"}
    check("every declared GatewayOutcome is explained or deliberately shared",
          not outcomes - explained - shared,
          f"unhandled: {sorted(outcomes - explained - shared)}")
    check("the outcomes App.tsx explains are ones the service actually declares",
          explained <= outcomes, f"renamed or removed: {sorted(explained - outcomes)}")
    for outcome in sorted(explained):
        check(f"App.tsx has wording for the '{outcome}' gateway outcome",
              outcome in app_text)
    check("the gateway failures are worded in Hindi as well as English",
          app_text.count("गेटवे") >= 4,
          "a Hindi-speaking user gets an English network fault")

    # The greeting is read aloud by screen readers on load, so claiming readiness
    # for a feature that cannot run is the same defect as a fabricated scene
    # description, only quieter.
    check("the load greeting does not claim readiness when no answer path exists",
          re.search(r"keyAvailability\(\)\s*===\s*'none'", app_text) is not None)
    check("the greeting says what to do instead",
          "will not work yet" in app_text)

    # Dead-code regression guards. 16 of audioService's 27 static methods were
    # unreachable from any caller; the first removal pass also deleted the class
    # closing brace and the module-level initVoices() call along with the last
    # dead method, which only tsc caught. Pin both facts so neither returns.
    removed_audio = ["triggerHardwareMic", "speakGatewayText", "recordVoiceAdaptive",
                     "recordWav", "encodeWAV", "sendVoiceToJarvis",
                     "sendVoiceToGateway", "openMicAnalytics", "stopMicAnalytics",
                     "speechRecently", "isSpeechRecognitionSupported",
                     "getAvailableVoices", "speakWithSvara", "setSvaraUrl",
                     "getSvaraUrl", "setSvaraEnabled", "isSvaraEnabled"]
    leftovers = [n for n in removed_audio
                 if re.search(rf"\b{n}\b", audio_text + app_text + vision_text)]
    check("the unreachable web audio methods stay removed", not leftovers,
          f"still referenced: {leftovers}")
    check("voice initialisation still runs at module load",
          re.search(r"^AudioService\.initVoices\(\);", audio_text, re.MULTILINE) is not None)
    check("the web app never POSTs speech to a localhost-only TTS server",
          "localhost:8000" not in audio_text)

    # ------------------------------------------------ retrying a publish by hand
    # A main run was cancelled mid-build, so the publish step never ran. GitHub
    # then refused to re-run it - "cannot be rerun; its workflow file may be
    # broken", because the workflow had been edited since - and the only recovery
    # left was to push another commit to main. workflow_dispatch removes that dead
    # end. Matched by line anchor rather than substring on purpose: the trigger is
    # explained in a comment directly above it, so the bare word appears in the
    # file whether or not the trigger does.
    workflow_text = (REPO_ROOT / ".github" / "workflows" / "android.yml").read_text()
    check("the APK workflow restores a stable signing key",
          "Restore stable Android signing key" in workflow_text
          and "blindsight-android-signing-v1" in workflow_text
          and "actions/cache/restore@v4" in workflow_text)
    check("a PR build cannot replace the main signing key",
          "github.ref == 'refs/heads/main'" in workflow_text
          and "actions/cache/save@v4" in workflow_text)
    keepalive_path = REPO_ROOT / ".github" / "workflows" / "signing-key-keepalive.yml"
    keepalive_text = keepalive_path.read_text() if keepalive_path.is_file() else ""
    check("a scheduled job keeps the signing cache from expiring",
          "schedule:" in keepalive_text
          and "blindsight-android-signing-v1" in keepalive_text
          and "actions/cache/restore@v4" in keepalive_text
          and "actions/cache/save@v4" in keepalive_text)
    check("the keepalive cannot race a release into a different signing key",
          "group: android-signing-refs/heads/main" in keepalive_text
          and "group: android-signing-${{ github.ref }}" in workflow_text)
    check("a publish can be retriggered by hand",
          re.search(r"^ {2}workflow_dispatch:", workflow_text, re.MULTILINE) is not None)
    # Folded onto one line because the gate is written as a YAML >- block.
    flat_workflow = " ".join(workflow_text.split())
    check("the manual trigger still publishes only from main",
          "github.ref == 'refs/heads/main' && (github.event_name == 'push' || "
          "github.event_name == 'workflow_dispatch')" in flat_workflow,
          "a branch or pull-request run must never publish an APK")

    # ------------------------------------------------ claims the code must back
    # The report described a gateway served over HTTPS with token-gated APIs, rate
    # limiting, and a systemd service running gunicorn. None of that is in the
    # repository: server.py calls app.run() with no ssl_context, no route reads
    # BLINDSIGHT_API_TOKEN, nothing counts requests, and the unit's ExecStart is
    # Flask's own development server. The claims were withdrawn.
    #
    # Each check is conditional rather than a frozen phrase ban, so implementing
    # TLS or auth later does not fail the suite - only claiming them without them
    # does. The phrases tested are ones that appear only in a positive claim:
    # "no token-based access control" and "no rate limiting" are honest negations
    # in the corrected text, so testing those words would fail on the sentence
    # that tells the truth.
    report_path = REPO_ROOT / "docs" / "PROJECT_REPORT.md"
    unit_path = EDGE_DIR / "blindsight-voice.service"
    for label, path in (("PROJECT_REPORT.md", report_path),
                        ("blindsight-voice.service", unit_path)):
        assert path.is_file(), f"{label} is missing - the claims checks cannot run"
    report_text = report_path.read_text()
    server_source = (EDGE_DIR / "server.py").read_text()
    unit_text = unit_path.read_text()

    check("the report claims TLS only if the gateway actually serves it",
          "ssl_context" in server_source or "over HTTPS" not in report_text,
          "server.py has no ssl_context, so nothing is served over HTTPS")
    check("the report claims token-gated APIs only if a route checks a token",
          "BLINDSIGHT_API_TOKEN" in server_source or "token-gated" not in report_text,
          "no route reads BLINDSIGHT_API_TOKEN")
    check("a gunicorn entry point is claimed only if the unit starts one",
          "gunicorn" in unit_text or "systemd service with gunicorn" not in report_text,
          "ExecStart runs python server.py, Flask's development server")
    check("a certificate generator is claimed only if one exists",
          "openssl" in server_source or "generates self-signed HTTPS" not in report_text,
          "no TLS or certificate code exists in the tree")

    # ------------------------------------------------- optional access policy
    # BLINDSIGHT_API_TOKEN and BLINDSIGHT_CHAT_RATE_LIMIT were documented for a
    # long time and read by nothing, so the gateway looked protected and was open.
    # They are implemented now. These exercise the real routes through the Flask
    # client rather than reading source text, because a policy that parses correctly
    # and does not fire is exactly the bug being fixed.
    registered = {str(r) for r in app.url_map.iter_rules()}
    # Public on purpose: liveness, static assets, the spoken clips, and the APK the
    # phone downloads to update itself. Anything else must be a deliberate choice.
    public_routes = {
        "/health", "/api/health", "/api/status",
        "/static/<path:filename>", "/audio/<path:filename>",
        "/BlindSight.apk", "/BlindSight-v1.0.0.apk", "/BlindSight-testing.apk",
        "/download/apk",
    }
    unclassified = registered - server.PROTECTED_ROUTES - public_routes
    check("every route is either protected or deliberately public",
          not unclassified,
          f"a new route shipped without deciding: {sorted(unclassified)}")
    check("no protected route is stale",
          server.PROTECTED_ROUTES <= registered,
          f"not registered: {sorted(server.PROTECTED_ROUTES - registered)}")
    check("the routes that spend the key or expose a frame are the protected ones",
          {"/api/chat", "/api/llm", "/api/transcribe", "/api/latest-frame",
           "/analyse"} <= server.PROTECTED_ROUTES)
    check("health stays public so a status check can tell offline from unauthorised",
          not ({"/health", "/api/health"} & server.PROTECTED_ROUTES))
    # Pinned to the call site, not the word: the comment above it explains why
    # compare_digest is used, so a mutation back to == leaves the word in the file
    # and a substring test passes. Tried, and it did.
    check("the token is compared with a constant-time helper, not ==",
          re.search(r"hmac\.compare_digest\(\s*supplied",
                    (EDGE_DIR / "server.py").read_text()) is not None,
          "a == comparison short-circuits on the first differing byte")

    saved_token = os.environ.pop("BLINDSIGHT_API_TOKEN", None)
    saved_limit = os.environ.pop("BLINDSIGHT_CHAT_RATE_LIMIT", None)
    try:
        # Open by default: upgrading the gateway must not break a working install.
        server._rate_hits.clear()
        r = client.post("/api/chat", json={"prompt": "hello"})
        check("an unconfigured gateway does not start returning 401",
              r.status_code != 401, f"got {r.status_code}")
        check("/health reports that the gateway is open",
              client.get("/health").get_json().get("auth_required") is False)

        os.environ["BLINDSIGHT_API_TOKEN"] = "none"
        check("a placeholder token means open, not a token equal to 'none'",
              client.get("/health").get_json().get("auth_required") is False
              and client.post("/api/chat", json={"prompt": "hi"}).status_code != 401)

        # A token pasted with an accent or a smart quote used to be a 500 on every
        # protected route: hmac.compare_digest raises TypeError on non-ASCII str.
        # It must be an ordinary 401 for the wrong value and success for the right
        # one. The transport is latin-1, so this uses an accented token that a real
        # HTTP header can carry.
        os.environ["BLINDSIGHT_API_TOKEN"] = "pässwörd-token-1234"
        r_no = client.post("/api/chat", json={"prompt": "hi"})
        r_wrong = client.post("/api/chat", json={"prompt": "hi"},
                              headers={"Authorization": "Bearer wrong"})
        check("a non-ASCII gateway token answers 401, not 500",
              r_no.status_code == 401 and r_wrong.status_code == 401,
              f"no header -> {r_no.status_code}, wrong -> {r_wrong.status_code}")
        r_right = client.post(
            "/api/chat", json={"prompt": "hi"},
            headers={"Authorization": "Bearer pässwörd-token-1234"})
        check("the right non-ASCII token is still accepted",
              r_right.status_code != 401,
              f"got {r_right.status_code}")

        os.environ["BLINDSIGHT_API_TOKEN"] = "tok_test_secret"
        body = {"prompt": "what is ahead of me"}
        check("a protected route refuses a request with no token",
              client.post("/api/chat", json=body).status_code == 401)
        check("a protected route refuses the wrong token",
              client.post("/api/chat", json=body,
                          headers={"Authorization": "Bearer tok_wrong"}).status_code == 401)
        check("the refusal says what to do about it",
              "BLINDSIGHT_API_TOKEN" in str(
                  client.post("/api/chat", json=body).get_json()))
        check("the right token in an Authorization header is accepted",
              client.post("/api/chat", json=body,
                          headers={"Authorization": "Bearer tok_test_secret"}
                          ).status_code != 401)
        check("the right token in the alternative header is accepted",
              client.post("/api/chat", json=body,
                          headers={"X-BlindSight-Token": "tok_test_secret"}
                          ).status_code != 401)
        check("health still answers with no token while auth is on",
              client.get("/health").status_code == 200)
        check("a CORS preflight is not turned into a 401",
              client.options("/api/chat").status_code != 401,
              "the browser would report a network error instead of the real cause")
        check("/health reports that auth is now required",
              client.get("/health").get_json().get("auth_required") is True)

        # The startup banner goes to the journal. It must describe the policy
        # without ever printing the credential, and it must say when a token is
        # short enough to guess.
        import io
        banner = io.StringIO()
        os.environ["BLINDSIGHT_API_TOKEN"] = "tok_test_secret_long_enough"
        os.environ["BLINDSIGHT_CHAT_RATE_LIMIT"] = "20"
        with contextlib.redirect_stdout(banner):
            server.announce_access_policy()
        check("the startup banner reports auth on",
              "token auth ON" in banner.getvalue(), banner.getvalue()[:200])
        check("the startup banner never prints the token",
              "tok_test_secret_long_enough" not in banner.getvalue(),
              "a credential in the journal is a credential for anyone with it")

        weak_banner = io.StringIO()
        os.environ["BLINDSIGHT_API_TOKEN"] = "blindsight"
        with contextlib.redirect_stdout(weak_banner):
            server.announce_access_policy()
        check("a short token is named as weak at startup",
              "short enough to guess" in weak_banner.getvalue(),
              weak_banner.getvalue()[:300])
        check("the weak-token warning offers a generator, not a lecture",
              "secrets.token_urlsafe" in weak_banner.getvalue())
        check("the weak-token warning does not print the token either",
              "blindsight" not in weak_banner.getvalue())
        # Restore the token the rate-limit block below authenticates with.
        os.environ["BLINDSIGHT_API_TOKEN"] = "tok_test_secret"

        # Rate limiting, on the same client.
        os.environ["BLINDSIGHT_CHAT_RATE_LIMIT"] = "3"
        server._rate_hits.clear()
        codes = [client.post("/api/chat", json=body,
                             headers={"Authorization": "Bearer tok_test_secret"}
                             ).status_code for _ in range(5)]
        check("the limit allows its own count and then answers 429",
              codes[:3] == [200, 200, 200] and codes[3:] == [429, 429], f"{codes}")
        blocked = client.post("/api/chat", json=body,
                              headers={"Authorization": "Bearer tok_test_secret"})
        check("a 429 carries Retry-After so a caller can wait instead of guessing",
              int(blocked.headers.get("Retry-After", "0")) > 0)
        check("a 429 says how many requests are allowed",
              "3 requests a minute" in str(blocked.get_json()))
        check("GETs are exempt, so the camera poll is not throttled by a chat limit",
              all(client.get("/health").status_code == 200 for _ in range(6)))
        os.environ["BLINDSIGHT_CHAT_RATE_LIMIT"] = "not-a-number"
        check("an unparsable limit disables limiting rather than blocking everything",
              client.get("/health").get_json().get("rate_limit_per_minute") == 0)
        os.environ["BLINDSIGHT_CHAT_RATE_LIMIT"] = "0"
        check("a limit of 0 means no limit",
              client.get("/health").get_json().get("rate_limit_per_minute") == 0)
    finally:
        server._rate_hits.clear()
        for name, saved in (("BLINDSIGHT_API_TOKEN", saved_token),
                            ("BLINDSIGHT_CHAT_RATE_LIMIT", saved_limit)):
            if saved is None:
                os.environ.pop(name, None)
            else:
                os.environ[name] = saved

    # --------------------------------------------------- production entry point
    # requirements.txt has declared gunicorn for a long time and nothing invoked it,
    # while the report described a gunicorn service. wsgi.py is that entry point now.
    # The trap it has to avoid: the wake-word microphone listener used to start only
    # inside server.py's __main__ block, which gunicorn never executes, so switching
    # the unit to gunicorn would have silently made the gateway deaf.
    wsgi = EDGE_DIR / "wsgi.py"
    check("a gunicorn entry point exists", wsgi.is_file())
    if wsgi.is_file():
        wsgi_text = wsgi.read_text()
        check("the gunicorn entry point exposes the Flask app",
              re.search(r"^app\s*=\s*server\.app", wsgi_text, re.MULTILINE) is not None)
        for needed, why in (("announce_access_policy",
                             "a gunicorn start would not say whether it is open"),
                            ("start_voice_listener",
                             "a gunicorn start would silently lose the wake-word mic")):
            # An uncommented call at statement level. "# server.start_voice_listener()"
            # contains the name, so a substring test passed a mutation that removed it.
            check(f"wsgi.py calls {needed}",
                  re.search(rf"^\s*server\.{needed}\(\)", wsgi_text,
                            re.MULTILINE) is not None, why)
        check("both entry points share one voice-listener start, so neither can drift",
              "start_voice_listener" in (EDGE_DIR / "server.py").read_text())
        server_entry = (EDGE_DIR / "server.py").read_text()
        jarvis_source = (EDGE_DIR / "jarvis_voice.py").read_text()
        check("the gateway never starts a continuous wake-word microphone loop",
              "start_background_mic_listener()" not in server_entry
              and "Continuous wake-word listening is disabled" in server_entry,
              "a gateway microphone may open only for an explicit request")
        check("the voice engine has no background wake-word recording loop",
              "while not self._stop_listener.is_set()" not in jarvis_source
              and "microphone capture is tap/request-triggered only" in jarvis_source,
              "the old listener reopened the microphone and listened forever")
        # Whitespace-normalised: the explanation is prose and wraps, so a phrase
        # split across two lines is not a missing phrase.
        wsgi_flat = re.sub(r"\s+", " ", wsgi_text)
        check("the one-worker requirement is written down where it can be read",
              "--workers 1" in wsgi_flat and "process memory" in wsgi_flat,
              "several workers each get their own MIC_LOCK, ASSISTANT_LOCK and "
              "frame store, so the locks stop locking")

    unit_text = (EDGE_DIR / "blindsight-voice.service").read_text()
    check("the systemd service starts gunicorn rather than Flask's dev server",
          "gunicorn" in unit_text and "wsgi:app" in unit_text,
          "ExecStart must not be `python server.py`")
    # Read out of ExecStart only. The unit carries a comment explaining the
    # one-worker rule, so "--workers 1" survives a mutation to --workers 4 and a
    # whole-file substring test passed it.
    exec_start = re.search(r"ExecStart=(.*?)(?=\n[A-Z]\w+=|\n\[|\Z)", unit_text,
                           re.DOTALL)
    check("the unit has an ExecStart line to read", exec_start is not None)
    check("the service pins one worker, because the gateway keeps state in memory",
          exec_start is not None and "--workers 1" in exec_start.group(1),
          f"ExecStart says: {exec_start.group(1).split() if exec_start else None}")
    check("the service raises the timeout above gunicorn's 30 s default",
          re.search(r"--timeout\s+(\d+)", unit_text) is not None
          and int(re.search(r"--timeout\s+(\d+)", unit_text).group(1)) > 30,
          "a YOLOv8n frame is ~1.5 s and a cloud call is longer")
    check("the service loads .env itself, not only through python-dotenv",
          "EnvironmentFile=" in unit_text)

    # ------------------------------------------------------- model path override
    # A bad override used to return None immediately and skip the built-in search,
    # silently disabling detection - and the old template shipped the value
    # "default", so copying it turned Tier-1 vision off with no error anywhere.
    # importlib is already imported at module level; a local import here would
    # shadow it for the whole function and break the earlier spec_from_file_location
    # call. Ruff flagged it as F823 and the run died with UnboundLocalError.
    if str(EDGE_DIR) not in sys.path:
        sys.path.insert(0, str(EDGE_DIR))
    vision_ai = importlib.import_module("vision_ai")
    # The repository ships no model - setup_local_ai.sh downloads one - so
    # get_model_path() returns None here and a comparison of None == None passed
    # every mutation. Create a stand-in for the duration so the check has something
    # to find, then remove it.
    model_dir = EDGE_DIR / "models"
    stand_in = model_dir / "yolov8n.onnx"
    created = not stand_in.exists()
    saved_model = os.environ.get("BLINDSIGHT_MODEL_PATH")
    try:
        if created:
            model_dir.mkdir(parents=True, exist_ok=True)
            stand_in.write_bytes(b"stand-in for the check, not a real ONNX model")
        real_model = vision_ai.get_model_path()
        check("the model search finds a model that is actually there",
              real_model == stand_in.resolve() or real_model == stand_in,
              f"got {real_model} - without this the checks below prove nothing")
        for bad in ("/nonexistent/yolov8n.onnx", "default", "none"):
            os.environ["BLINDSIGHT_MODEL_PATH"] = bad
            check(f"a bad BLINDSIGHT_MODEL_PATH={bad!r} still finds the real model",
                  vision_ai.get_model_path() == real_model,
                  f"got {vision_ai.get_model_path()} - detection would be silently off")
        good = stand_in.resolve()
        os.environ["BLINDSIGHT_MODEL_PATH"] = str(good)
        check("a valid BLINDSIGHT_MODEL_PATH override is honoured",
              vision_ai.get_model_path() == good)
    finally:
        if saved_model is None:
            os.environ.pop("BLINDSIGHT_MODEL_PATH", None)
        else:
            os.environ["BLINDSIGHT_MODEL_PATH"] = saved_model
        if created:
            stand_in.unlink(missing_ok=True)

    # ------------------------------------------- server-side key transport
    # Gemini accepts the key in x-goog-api-key. Keeping it out of the URL means
    # a provider exception, requests debug line, or proxy log cannot capture it.
    jarvis_source = (EDGE_DIR / "jarvis_voice.py").read_text()
    check("the gateway does not put the Gemini key in a URL query",
          "generateContent?key=" not in jarvis_source)
    check("the gateway sends the Gemini key in the x-goog-api-key header",
          jarvis_source.count('"x-goog-api-key": api_key') >= 2)
    check("gateway provider errors do not dump response bodies into logs",
          "status {resp.status_code}: {resp.text" not in jarvis_source)
    android_repo = (REPO_ROOT / "app" / "src" / "main" / "java" / "com"
                    / "example" / "data" / "repository"
                    / "CompanionRepository.kt")
    android_source = android_repo.read_text()
    check("the Android Gemini call also keeps its key out of the URL",
          "generateContent?key=" not in android_source
          and 'setRequestProperty("x-goog-api-key", apiKey)' in android_source)

    # ------------------------------------------ Vercel AI proxy (/api/ai)
    # The public site used to read VITE_GEMINI_API_KEY / VITE_GROQ_API_KEY and
    # call providers from the browser. Anything Vite inlines is public, so that
    # was an API-key disclosure, not a configuration detail. The endpoint below
    # is the new boundary: browser -> same-origin function -> provider.
    ai_path = REPO_ROOT / "api" / "ai.py"
    ai_module = None
    if ai_path.is_file():
        spec = importlib.util.spec_from_file_location("vercel_ai", ai_path)
        ai_module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(ai_module)
        check("api/ai.py loads", True)
    else:
        check("api/ai.py exists", False, str(ai_path))

    vite_source = (REPO_ROOT / "vite.config.ts").read_text()
    check("the Vite AI proxy presents the upstream origin, not localhost",
          vite_source.count("headers: { Origin: publicAiOrigin }") == 2
          and "const publicAiOrigin" in vite_source)

    check("Vite does not expose GEMINI_ variables to the browser bundle",
          "GEMINI_" not in (re.search(r"envPrefix\s*:\s*\[[^]]*\]",
                                     vite_source).group(0)
                           if re.search(r"envPrefix\s*:\s*\[[^]]*\]",
                                        vite_source) else ""),
          "a provider key in the public bundle is a disclosed key")
    check("VITE_ is the only browser environment prefix",
          re.search(r"envPrefix\s*:\s*\[\s*['\"]VITE_['\"]\s*,?\s*\]",
                    vite_source) is not None)

    vercel_config = json.loads((REPO_ROOT / "vercel.json").read_text())
    rewrite_sources = [rule.get("source", "")
                       for rule in vercel_config.get("rewrites", [])]
    check("the Vercel SPA rewrite does not swallow /api/ai",
          all("api/" in source or not source.startswith("/(")
              for source in rewrite_sources)
          and any("api/" in source for source in rewrite_sources),
          str(rewrite_sources))
    vercel_ignore = (REPO_ROOT / ".vercelignore").read_text().splitlines()
    check("Vercel does not ignore the api function directory",
          all(line.strip().strip("/") != "api" for line in vercel_ignore))

    check("the browser client has no direct provider endpoint",
          "generativelanguage.googleapis.com" not in vision_text
          and "api.groq.com" not in vision_text)
    check("the browser client never reads a public provider key",
          "VITE_GEMINI_API_KEY" not in vision_text
          and "VITE_GROQ_API_KEY" not in vision_text
          and "import.meta.env?.GEMINI_API_KEY" not in vision_text)
    check("the web app calls the same-origin server endpoint",
          "SERVER_AI_PATH = '/api/ai'" in vision_text
          and "queryServer(prompt, langCode" in vision_text)
    check("the Pi gateway remains the fallback after the server endpoint",
          re.search(r"queryServer\(prompt, langCode\)[\s\S]{0,180}?"
                    r"queryGateway\(prompt, langCode\)", vision_text) is not None)
    check("the server health probe controls the readiness claim",
          "probeServer" in app_text and "lastServerOutcome === 'ok'" in vision_text)
    check("the assistant reply is exposed as a polite live region",
          'role="status"' in app_text and 'aria-live="polite"' in app_text)

    if ai_module is not None:
        ai_source = (REPO_ROOT / "api" / "ai.py").read_text()
        check("the server provider client identifies itself to provider edges",
              '"User-Agent": "BlindSight-AI/1.5' in ai_source
              and '"Accept": "application/json"' in ai_source,
              "Groq rejects Python-urllib's default agent with a 403")
        check("the server Gemini fallback list has current non-preview models",
              '"gemini-3.5-flash"' in ai_source
              and '"gemini-2.5-flash"' in ai_source
              and '"gemini-3.8-flash"' in ai_source)
        check("one provider cannot consume the whole vision request budget",
              "gemini_deadline = min(deadline, time.monotonic() + 12.0)" in ai_source)
        saved_env = {
            name: os.environ.get(name)
            for name in ("GEMINI_API_KEY", "GROQ_API_KEY", "GEMINI_MODEL",
                         "GROQ_MODEL", "GROQ_VISION_MODEL", "BLINDSIGHT_AI_PROVIDER")
        }
        original_post_json = ai_module._post_json
        try:
            for name in saved_env:
                os.environ.pop(name, None)
            ai_module._post_json = lambda *a, **k: (
                (_ for _ in ()).throw(AssertionError("network called without a key"))
            )
            status, body = ai_module.answer({"prompt": "hello"})
            check("the endpoint is inert until a server key is configured",
                  status == 503 and body == {"error": "no_server_key"}, str(body))
            check("the no-key response names no credential",
                  "key" not in json.dumps(body).lower().replace("no_server_key", ""))

            os.environ["GEMINI_API_KEY"] = "none"
            check("placeholder values are not treated as a configured key",
                  ai_module.configured_providers() == [])
            os.environ["GEMINI_API_KEY"] = "gemini_fake_key_for_test_only"
            os.environ["GROQ_API_KEY"] = "groq_fake_key_for_test_only"
            os.environ["BLINDSIGHT_AI_PROVIDER"] = "gemini"
            calls = []

            def fake_provider(url, payload, headers, timeout):
                calls.append({"url": url, "payload": payload, "headers": headers})
                return {"candidates": [{"content": {"parts": [
                    {"text": "The doorway is clear."}
                ]}}]}

            ai_module._post_json = fake_provider
            status, body = ai_module.answer({
                "prompt": "what is ahead?",
                "lang": "en",
                "image": "data:image/jpeg;base64," + base64.b64encode(
                    FAKE_JPEG).decode(),
            })
            call = calls[-1]
            check("a configured Gemini key produces a server-side answer",
                  status == 200 and body.get("reply") == "The doorway is clear.",
                  str(body))
            check("the provider key travels in a header, not a URL",
                  "gemini_fake_key_for_test_only" in call["headers"].get(
                      "x-goog-api-key", "")
                  and "key=" not in call["url"]
                  and "gemini_fake_key_for_test_only" not in call["url"])
            check("an image is attached only when the provider really received it",
                  body.get("imageAttached") is True
                  and "inline_data" in call["payload"]["contents"][0]["parts"][1])
            generation = call["payload"]["generationConfig"]
            check("the camera request leaves room for a complete spoken answer",
                  generation.get("maxOutputTokens", 0) >= 180
                  and generation.get("thinkingConfig") == {"thinkingBudget": 0},
                  str(generation))
            check("the response never echoes the provider key",
                  "gemini_fake_key_for_test_only" not in json.dumps(body))

            status, body = ai_module.answer({"prompt": "hello", "lang": "pa"})
            call = calls[-1]
            check("a text-only request carries no image part",
                  status == 200 and body.get("imageAttached") is False
                  and all("inline_data" not in part
                          for part in call["payload"]["contents"][0]["parts"]))
            check("Punjabi is sent as the response language, not defaulted silently",
                  "Punjabi" in call["payload"]["contents"][0]["parts"][0]["text"])

            # Groq receives the image only through its vision path.
            os.environ["BLINDSIGHT_AI_PROVIDER"] = "groq"
            ai_module._post_json = lambda *a, **k: {
                "choices": [{"message": {"content": "A chair is on your left."}}]
            }
            status, body = ai_module.answer({
                "prompt": "what is ahead?",
                "image": "data:image/jpeg;base64," + base64.b64encode(
                    FAKE_JPEG).decode(),
            })
            check("a forced provider is honoured without exposing its key",
                  status == 200 and body.get("provider") == "groq"
                  and body.get("imageAttached") is True
                  and "groq_fake_key_for_test_only" not in json.dumps(body),
                  str(body))

            status, body = ai_module.answer({"prompt": "   "})
            check("an empty prompt is a client error, not a provider call",
                  status == 400 and body == {"error": "missing_prompt"}, str(body))
            status, body = ai_module.answer({
                "prompt": "look", "image": "data:text/plain;base64,AAAA",
            })
            check("a non-image data URL is refused",
                  status == 400 and body == {"error": "invalid_image"}, str(body))
            status, body = ai_module.answer({
                "prompt": "look", "image": "data:image/jpeg;base64,!!!not-base64!!!",
            })
            check("a corrupt image is refused rather than sent upstream",
                  status == 400 and body == {"error": "invalid_image"}, str(body))
            fake_png_label = base64.b64encode(FAKE_JPEG).decode()
            status, body = ai_module.answer({
                "prompt": "look",
                "image": "data:image/png;base64," + fake_png_label,
            })
            check("a JPEG labelled as PNG is refused rather than mislabelled upstream",
                  status == 400 and body == {"error": "invalid_image"}, str(body))

            # Provider failures must never reveal the provider response body or
            # an exception string: either can include the credential.
            def failing_provider(url, payload, headers, timeout):
                raise ai_module.ProviderFailure(502, "provider_failed")

            ai_module._post_json = failing_provider
            status, body = ai_module.answer({"prompt": "hello"})
            check("a provider failure returns a generic non-secret error",
                  status == 502 and body == {"error": "provider_failed"}, str(body))

            os.environ["BLINDSIGHT_AI_PROVIDER"] = "gemini"

            def gemini_limited_groq_ok(url, payload, headers, timeout):
                if "generativelanguage.googleapis.com" in url:
                    raise ai_module.ProviderFailure(429, "provider_rate_limited")
                return {"choices": [{"message": {
                    "content": "The path is clear."
                }}]}

            ai_module._post_json = gemini_limited_groq_ok
            status, body = ai_module.answer({
                "prompt": "what is ahead?",
                "image": "data:image/jpeg;base64," + base64.b64encode(
                    FAKE_JPEG).decode(),
            })
            check("a Gemini quota failure falls through to configured Groq vision",
                  status == 200 and body.get("provider") == "groq"
                  and body.get("imageAttached") is True, str(body))

            groq_models = []

            def groq_model_fallback(url, payload, headers, timeout):
                model = payload.get("model", "")
                groq_models.append(model)
                if model == "qwen/qwen3.8-27b":
                    raise ai_module.ProviderFailure(429, "provider_rate_limited")
                return {"choices": [{"message": {"content": "A chair is ahead."}}]}

            ai_module._post_json = groq_model_fallback
            os.environ["BLINDSIGHT_AI_PROVIDER"] = "groq"
            status, body = ai_module.answer({
                "prompt": "what is ahead?",
                "image": "data:image/jpeg;base64," + base64.b64encode(
                    FAKE_JPEG).decode(),
            })
            check("a Groq model quota failure tries another vision model",
                  status == 200 and body.get("provider") == "groq"
                  and len(groq_models) >= 2 and groq_models[0] == "qwen/qwen3.8-27b",
                  str(body))

            def all_limited(url, payload, headers, timeout):
                raise ai_module.ProviderFailure(429, "provider_rate_limited")

            ai_module._post_json = all_limited
            status, body = ai_module.answer({"prompt": "hello"})
            check("provider rate limiting is reported as retryable",
                  status == 429 and body == {"error": "provider_rate_limited"},
                  str(body))

            probe = ai_module.handler.__new__(ai_module.handler)
            probe.headers = {"Origin": "https://evil.example",
                             "Host": "blindsight.example"}
            check("a cross-site browser Origin is refused",
                  probe._origin_allowed() is False)
            probe.headers = {"Origin": "https://blindsight.example",
                             "Host": "blindsight.example"}
            check("the same-origin browser request is allowed",
                  probe._origin_allowed() is True)
            probe.headers = {"Host": "blindsight.example"}
            check("native clients without an Origin header are allowed",
                  probe._origin_allowed() is True)
        finally:
            ai_module._post_json = original_post_json
            for name, value in saved_env.items():
                if value is None:
                    os.environ.pop(name, None)
                else:
                    os.environ[name] = value

    # The built browser bundle is the artifact users actually receive. A source
    # check alone would miss a future Vite envPrefix or define regression.
    dist_assets = REPO_ROOT / "dist" / "assets"
    if dist_assets.is_dir():
        bundles = "\n".join(p.read_text(errors="replace")
                            for p in dist_assets.glob("*.js"))
        check("the built browser bundle has no direct provider endpoint",
              "generativelanguage.googleapis.com" not in bundles
              and "api.groq.com" not in bundles)
        check("the built browser bundle contains no provider credential",
              re.search(r"\bAIza[0-9A-Za-z_-]{30,}\b", bundles) is None
              and re.search(r"\bgsk_[A-Za-z0-9_-]{20,}\b", bundles) is None
              and re.search(r"\bAQ\.[A-Za-z0-9_-]{40,}\b", bundles) is None)
        check("the built browser bundle calls only the same-origin AI path",
              "/api/ai" in bundles)

    gateway_server_source = (EDGE_DIR / "server.py").read_text()
    check("gateway Groq transcription uses the provider-compatible user agent",
          '"User-Agent": "BlindSight-Gateway/1.0"' in gateway_server_source
          and 'GROQ_TRANSCRIBE_URL' in gateway_server_source)
    check("gateway Gemini vision has current model fallbacks",
          '"gemini-3.5-flash"' in gateway_server_source
          and '"gemini-2.5-flash"' in gateway_server_source)

    # ------------------------------------------------- keyless camera vision
    # The Android app no longer ships a provider key. It posts the captured
    # frame to the gateway's already-authenticated /api/llm route, and the
    # gateway asks whichever provider it has configured. A reply only counts
    # when the gateway confirms that it sent that frame to a vision model.
    camera_env = {
        name: os.environ.get(name)
        for name in ("GROQ_API_KEY", "GEMINI_API_KEY", "BLINDSIGHT_AI_PROVIDER")
    }
    saved_requests = sys.modules.get("requests")
    try:
        class _VisionRequests:
            RequestException = type("RequestException", (Exception,), {})
            sent: ClassVar[list] = []

            @classmethod
            def post(cls, url, **kwargs):
                cls.sent.append({
                    "url": url,
                    "headers": kwargs.get("headers") or {},
                    "json": kwargs.get("json") or {},
                    "timeout": kwargs.get("timeout"),
                })
                if "generativelanguage.googleapis.com" in url:
                    payload = {"candidates": [{"content": {"parts": [
                        {"text": "A chair is on your left."}
                    ]}}]}
                else:
                    payload = {"choices": [{"message": {
                        "role": "assistant",
                        "content": "A chair is on your left.",
                    }}]}
                return type("Response", (), {
                    "status_code": 200,
                    "json": lambda self: payload,
                })()

        sys.modules["requests"] = _VisionRequests
        image_url = "data:image/jpeg;base64," + base64.b64encode(FAKE_JPEG).decode()
        for name in camera_env:
            os.environ.pop(name, None)
        r = client.post("/api/llm", json={
            "prompt": "look into my camera",
            "image": image_url,
        })
        check("keyless vision is refused when the gateway has no provider key",
              r.status_code == 503
              and (r.get_json() or {}).get("error") == "no_groq_key",
              f"got {r.status_code} {str(r.get_json())[:100]}")

        os.environ["GEMINI_API_KEY"] = "gemini_fake_key_for_test_only"
        os.environ["BLINDSIGHT_AI_PROVIDER"] = "gemini"
        _VisionRequests.sent = []
        r = client.post("/api/llm", json={
            "prompt": "look into my camera",
            "lang": "pa",
            "image": image_url,
        })
        payload = r.get_json() or {}
        check("a Gemini-configured gateway answers a phone camera request",
              r.status_code == 200
              and payload.get("image_attached") is True
              and payload.get("provider") == "gemini", str(payload)[:140])
        call = _VisionRequests.sent[-1] if _VisionRequests.sent else {}
        parts = call.get("json", {}).get("contents", [{}])[0].get("parts", [])
        check("the gateway sends the Gemini frame as inline_data",
              any("inline_data" in part for part in parts)
              and call.get("headers", {}).get("x-goog-api-key")
              == "gemini_fake_key_for_test_only", str(call)[:120])
        check("the gateway tells Gemini the app's chosen language",
              "Punjabi" in parts[0].get("text", "") if parts else False,
              str(parts[:1])[:160])
        check("the Gemini key never appears in the camera response",
              "gemini_fake_key_for_test_only" not in json.dumps(payload))

        os.environ["GROQ_API_KEY"] = "gsk_fake_key_for_test_only_0000000"
        os.environ["BLINDSIGHT_AI_PROVIDER"] = "groq"
        _VisionRequests.sent = []
        r = client.post("/api/llm", json={
            "prompt": "look into my camera",
            "lang": "en",
            "image": image_url,
        })
        payload = r.get_json() or {}
        check("a Groq-configured gateway answers a phone camera request",
              r.status_code == 200
              and payload.get("image_attached") is True
              and payload.get("provider") == "groq", str(payload)[:140])
        call = _VisionRequests.sent[-1] if _VisionRequests.sent else {}
        content = call.get("json", {}).get("messages", [{}, {}])[1].get("content")
        check("the gateway sends the phone frame as a Groq image_url",
              isinstance(content, list)
              and any(part.get("type") == "image_url"
                      and str(part.get("image_url", {}).get("url", "")).startswith(
                          "data:image/jpeg;base64,")
                      for part in content if isinstance(part, dict)),
              str(content)[:180])
        check("the gateway uses its own Groq bearer token",
              call.get("headers", {}).get("Authorization")
              == "Bearer gsk_fake_key_for_test_only_0000000")
        check("the Groq key never appears in the camera response",
              "gsk_fake_key_for_test_only_0000000" not in json.dumps(payload))

        _VisionRequests.sent = []
        r = client.post("/api/llm", json={
            "prompt": "look into my camera",
            "image": "data:image/jpeg;base64,!!!not-base64!!!",
        })
        check("a corrupt camera frame is refused before a provider is called",
              r.status_code == 400
              and (r.get_json() or {}).get("error") == "invalid_image"
              and _VisionRequests.sent == [],
              f"got {r.status_code} {str(r.get_json())[:100]}")
    finally:
        for name, value in camera_env.items():
            if value is None:
                os.environ.pop(name, None)
            else:
                os.environ[name] = value
        if saved_requests is None:
            sys.modules.pop("requests", None)
        else:
            sys.modules["requests"] = saved_requests

    # /api/chat is the web app's gateway fallback. It used to classify "look
    # into my camera" as an ordinary text question, store the frame, then answer
    # without it. The route must pass the frame to its assistant as vision.
    class _VisionAssistant:
        def __init__(self):
            self.calls = []

        def route_command(self, command, **kwargs):
            self.calls.append({"command": command, **kwargs})
            return "A chair is on your left."

    original_assistant = server.jarvis_assistant
    try:
        fake_assistant = _VisionAssistant()
        server.jarvis_assistant = fake_assistant
        r = client.post("/api/chat", json={
            "prompt": "look into my camera",
            "lang": "en",
            "image": image_url,
        })
        payload = r.get_json() or {}
        call = fake_assistant.calls[-1] if fake_assistant.calls else {}
        check("the gateway treats 'look into my camera' as a vision request",
              call.get("force_vision") is True
              and call.get("has_uploaded_image") is True, str(call)[:160])
        check("the uploaded phone frame is passed to the vision route",
              call.get("image_path") == server.LATEST_FRAME, str(call)[:160])
        check("the gateway confirms to the web client that it attached the frame",
              r.status_code == 200 and payload.get("image_attached") is True,
              str(payload)[:160])
    finally:
        server.jarvis_assistant = original_assistant

    # Source-level phone checks. They run on a machine without the Android SDK
    # and pin the two app regressions this request is about.
    android_repo = (
        REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
        / "data" / "repository" / "CompanionRepository.kt"
    ).read_text()
    android_screen = (
        REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
        / "ui" / "BlindSightScreen.kt"
    ).read_text()
    check("Android sends a camera frame to the gateway's model route",
          'put("image", "data:image/jpeg;base64,$imageBase64")' in android_repo
          and '"$base/api/llm"' in android_repo)
    check("Android accepts only a reply that confirms image attachment",
          "json.optBoolean(\"image_attached\", false)" in android_repo
          and "json.optBoolean(\"imageAttached\", false)" in android_repo)
    android_gradle = (REPO_ROOT / "app" / "build.gradle.kts").read_text()
    check("Android camera vision also works without a local Pi gateway",
          'private val hostedVisionUrl = BuildConfig.HOSTED_VISION_URL' in android_repo
          and 'url = hostedVisionUrl' in android_repo
          and '?: "https://blindsightai.vercel.app/api/ai"' in android_gradle)
    check("the emulator can point the real camera flow at the release preview",
          'buildConfigField("String", "HOSTED_VISION_URL"' in android_gradle
          and 'bsHostedVisionUrl' in android_gradle)
    check("the hosted vision fallback never receives the Pi gateway token",
          "if (attachGatewayToken) attachGatewayAuthorization(this)" in android_repo
          and "attachGatewayToken = false" in android_repo)
    check("the unreachable default glasses hotspot is not a vision dependency",
          "private fun hasCustomGateway(): Boolean" in android_repo
          and "if (hasCustomGateway())" in android_repo
          and 'saved.contains("blindsightai.vercel.app")' in android_repo)
    check("Android keeps its gateway bearer token on the gateway call",
          "attachGatewayAuthorization(this)" in android_repo)
    check("the app no longer resumes a recognizer on activity resume",
          "resumeWakeWordListening" not in (
              REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
              / "MainActivity.kt"
          ).read_text())
    app_tsx = (REPO_ROOT / "src" / "App.tsx").read_text()
    check("the web microphone is tap-only, not continuous browser recognition",
          "recog.continuous = false" in app_tsx
          and "recog.continuous = true" not in app_tsx
          and app_tsx.count("handleStartListening();") >= 1)
    settings_text = (
        REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "example"
        / "ui" / "components" / "SettingsDialog.kt"
    ).read_text()
    check("settings no longer advertise a hands-free wake phrase",
          "Voice Wake Words" not in settings_text
          and "Say either of these anytime hands-free" not in settings_text
          and "No wake word" in settings_text)
    check("the glasses chip never shows the raw idle enum",
          '"Glasses not connected."' in android_screen
          and '"BT glasses: $linkState"' not in android_screen)
    check("the glasses chip preserves scanning and connecting states",
          '"Scanning for glasses"' in android_screen
          and '"Connecting to glasses"' in android_screen)
    check("the header chip uses the same human connection label",
          '"Glasses Disconnected"' not in android_screen
          and "text = glassesConnectionLabel(" in android_screen)
    check("the web app recognises the spoken camera-look request",
          "'look into my camera'" in (
              REPO_ROOT / "src" / "services" / "visionAi.ts"
          ).read_text())
    jarvis_text = (EDGE_DIR / "jarvis_voice.py").read_text()
    check("the gateway assistant treats a camera-look phrase as vision",
          r"\blook\b[^.?!]*\bcamera\b" in jarvis_text)
    check("the gateway assistant has a Groq multimodal vision fallback",
          "def query_groq_vision(" in jarvis_text
          and "groq_vision_reply = self.query_groq_vision(" in jarvis_text)
    check("an uploaded frame can force the assistant's vision route",
          "force_vision: bool = False" in jarvis_text
          and "force_vision=needs_vision and frame_to_use is not None" in
          (EDGE_DIR / "server.py").read_text())

    # ------------------------------------------------------------ front page
    index_source = (REPO_ROOT / "index.html").read_text()
    technical_source = (REPO_ROOT / "technical.html").read_text()
    check("the front page uses the same external theme as the reference page",
          '<link rel="stylesheet" href="/assets/css/style.css">' in index_source
          and '<link rel="stylesheet" href="/assets/css/style.css">' in technical_source)
    check("the front page is not a second, independent inline theme",
          "<style>" not in index_source)
    for component in ("ambient-glow-wrap", "nav-wrap", "hero-grid",
                      "glass-panel", "docs-layout", "toc-sidebar",
                      "doc-section", "footer-grid"):
        check(f"the front page carries the reference '{component}' component",
              component in index_source)
    check("the front page has a skip link and a main landmark",
          'class="skip" href="#main"' in index_source
          and 'id="main"' in index_source)
    style_source = (REPO_ROOT / "public" / "assets" / "css" / "style.css").read_text()
    check("the shared theme has a visible keyboard focus indicator",
          ":focus-visible" in style_source)
    check("the shared theme respects reduced motion",
          "prefers-reduced-motion" in style_source)
    main_js = (REPO_ROOT / "public" / "assets" / "js" / "main.js").read_text()
    check("the search index is page-aware, not links to absent anchors",
          "homeItems" in main_js and "referenceItems" in main_js
          and "data-page" in main_js)
    check("search results are filtered to anchors that exist on this page",
          "document.getElementById(item.href.slice(1))" in main_js)

    # ---------------------------------------------------------------- report
    failures = [r for r in RESULTS if not r[1].startswith("PASS")]
    for name, outcome in RESULTS:
        print(f"[{outcome.split()[0]:4}] {name}"
              + ("" if outcome == "PASS" else f" -> {outcome[5:]}"))
    print(f"\n{len(RESULTS) - len(failures)}/{len(RESULTS)} edge-server checks passed")

    with contextlib.suppress(OSError):
        Path(server.LATEST_FRAME).unlink(missing_ok=True)
        Path(tmpdir).rmdir()

    if failures:
        print("EDGE SERVER SAFETY CONTRACT BROKEN - do not ship.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
