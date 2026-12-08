#!/usr/bin/env python3
"""Verify a deployed BlindSight vision endpoint with a real JPEG.

This is intentionally a small stdlib-only check so it can run in GitHub
Actions before the emulator job. It never prints a credential and it fails
unless the server confirms that the uploaded image reached a vision provider.
"""

from __future__ import annotations

import base64
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

IMAGE = Path(__file__).resolve().parent / "fixtures" / "vision-test.jpg"


def _attempt(url: str) -> tuple[int, dict]:
    raw = IMAGE.read_bytes()
    if not raw.startswith(b"\xff\xd8\xff"):
        raise SystemExit(f"{IMAGE} is not a JPEG")
    payload = json.dumps({
        "prompt": "Describe the visible shapes in one short sentence.",
        "lang": "en",
        "image": "data:image/jpeg;base64," + base64.b64encode(raw).decode("ascii"),
    }).encode("utf-8")
    request = urllib.request.Request(
        url,
        data=payload,
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": "BlindSight-CI/1.0 (+https://blindsightai.vercel.app)",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=45) as response:
            return response.status, json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            body = json.loads(exc.read().decode("utf-8", errors="replace"))
        except (json.JSONDecodeError, OSError):
            body = {}
        return exc.code, body
    except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError) as exc:
        return 0, {"error": type(exc).__name__}


def main() -> int:
    if len(sys.argv) != 2:
        raise SystemExit("usage: check_hosted_vision.py https://host/api/ai")
    url = sys.argv[1]
    for attempt in range(4):
        status, payload = _attempt(url)
        reply = payload.get("reply")
        attached = payload.get("imageAttached") is True
        if status == 200 and attached and isinstance(reply, str) and reply.strip():
            print(json.dumps({
                "ok": True,
                "provider": payload.get("provider"),
                "model": payload.get("model"),
                "imageAttached": True,
                "reply": reply.strip()[:240],
            }))
            return 0
        # Provider quota can be shared with the public deployment. Retry a
        # rate limit, but never turn a missing image/key into a success.
        print(json.dumps({
            "ok": False,
            "attempt": attempt + 1,
            "status": status,
            "error": payload.get("error", "invalid_response"),
            "imageAttached": attached,
        }))
        if status != 429 or attempt == 3:
            break
        time.sleep(15 * (attempt + 1))
    return 1


if __name__ == "__main__":
    raise SystemExit(main())