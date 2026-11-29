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
import importlib
import json
import sys
import tempfile
from pathlib import Path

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

    # ------------------------------------------------------------- apk route
    resp = client.get("/download/apk")
    check(
        "apk route answers without a 500 (404 is fine when no APK is present)",
        resp.status_code in (200, 404),
        str(resp.status_code),
    )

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
