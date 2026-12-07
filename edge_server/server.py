#!/usr/bin/env python3
"""BlindSight Gateway Server.

Permanent, 100% Free, Local Edge AI Server.
Integrates:
- Open.Jarvis Audio Assistant Engine (Wake Word, Google STT, Edge-TTS Neural Voices)
- YOLOv8n ONNX Edge Reflex Obstacle Detection (ESP32-CAM)
- Local Intent Router & Multimodal Vision Perception
- Zero Mandatory API Keys (100% Free)
"""
from __future__ import annotations

import base64
import hmac
import json
import os
import sys
import tempfile
import threading
import time
from pathlib import Path
from urllib.parse import quote

from flask import Flask, Response, jsonify, request, send_file

SERVER_DIR = Path(__file__).resolve().parent
ROOT_DIR = SERVER_DIR.parent
RUNTIME_DIR = SERVER_DIR / "runtime"
RUNTIME_DIR.mkdir(parents=True, exist_ok=True)

if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

# Import Open.Jarvis Audio Engine
try:
    from jarvis_voice import jarvis_assistant, VoiceState
except ImportError as e:
    print(f"Warning: jarvis_voice failed to load: {e}")
    jarvis_assistant = None

# Import YOLOv8n ONNX vision reflex
try:
    import vision_ai
except ImportError:
    vision_ai = None

app = Flask(__name__)

# A Raspberry Pi 3B+ has 1 GB of RAM and request.get_data() buffers the whole
# body in memory. Without a ceiling, one oversized POST - a phone uploading a
# full-resolution photo, or anything hostile on the local network - can push the
# gateway into the OOM killer and take the vision tier down with it. 12 MB leaves
# room for a large base64 frame (a 5 MB JPEG becomes about 7 MB of JSON) while
# still refusing anything absurd.
MAX_UPLOAD_BYTES = 12 * 1024 * 1024
app.config["MAX_CONTENT_LENGTH"] = MAX_UPLOAD_BYTES

# Flask serves requests on parallel threads by default, and every voice route
# shares ONE jarvis_assistant object with ONE conversation history, plus ONE
# physical microphone. Two overlapping requests used to interleave their turns in
# that history and could both record from the mic at once, garbling each other.
MIC_LOCK = threading.Lock()
ASSISTANT_LOCK = threading.Lock()

# System state.
# SAFETY RULE: these globals must never claim a clear path by default. An empty
# string means "no analysis has happened", which downstream code treats as
# "no visual context" rather than as a safe-path assertion.
last_vision_description = ""
last_frame_timestamp = 0.0

# Vision analysis failed / never ran. Spoken to the user instead of a lie.
VISION_UNAVAILABLE = "Vision analysis is unavailable. I cannot confirm what is ahead."
VISION_FAILED = "Vision analysis failed. I cannot confirm the path is clear. Move carefully."

# Putting a whole answer into a GET query string makes a URL of several
# kilobytes once it is percent-encoded (Indic scripts triple in size). Servers
# and proxies reject those with 414, and the user's own words plus the answer
# land verbatim in every access log. Clients are given a POST endpoint instead;
# a GET URL is only offered for a reply short enough to stay a comfortable URL.
TTS_URL_TEXT_LIMIT = 180


def _tts_fields(reply: str, lang: str) -> dict:
    """How a client should turn one reply into speech."""
    fields = {"tts_endpoint": "/api/tts"}
    text = str(reply or "")
    if len(text) <= TTS_URL_TEXT_LIMIT:
        fields["tts_url"] = f"/api/tts?text={quote(text)}&lang={lang}"
    return fields

# Single place that writes the shared frame file. Writes are ATOMIC (tmp file +
# os.replace) so /api/latest-frame can never serve a half-written JPEG while a
# camera is still uploading - a torn frame would produce garbage detections.
LATEST_FRAME = RUNTIME_DIR / "latest.jpg"


def _store_frame(image_bytes: bytes) -> bool:
    """Atomically persist a JPEG frame. Returns True on success."""
    global last_frame_timestamp
    if not image_bytes or len(image_bytes) < 100:
        return False
    # The temporary name must be unique per call. It used to be a fixed
    # "latest.jpg.tmp", so two concurrent uploads (phone camera and glasses both
    # posting) wrote into the SAME temporary file and os.replace then published
    # whichever mixture survived - a torn JPEG, which yields garbage detections
    # and therefore garbage steering advice.
    try:
        handle, tmp_name = tempfile.mkstemp(
            dir=str(LATEST_FRAME.parent), prefix=".latest-", suffix=".jpg.tmp"
        )
        tmp_path = Path(tmp_name)
    except OSError as e:
        print(f"frame store failed: cannot create a temporary file: {e}")
        return False
    try:
        with os.fdopen(handle, "wb") as f:
            f.write(image_bytes)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp_path, LATEST_FRAME)
        last_frame_timestamp = time.time()
        return True
    except Exception as e:
        print(f"frame store failed: {e}")
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except Exception:
            pass
        return False


def _frame_age_seconds() -> float:
    """Seconds since the last stored frame; -1.0 when no frame exists."""
    if last_frame_timestamp <= 0:
        return -1.0
    return round(time.time() - last_frame_timestamp, 1)


def _safe_clip_path(filename: str):
    """Resolve an audio clip name inside the allowed directories only.

    The route uses <path:filename>, so a crafted name such as
    '../../etc/passwd' would otherwise let anyone on the LAN read arbitrary
    files from the Pi. Containment is enforced on the resolved path.
    """
    allowed_roots = [
        (ROOT_DIR / "public" / "audio").resolve(),
        (ROOT_DIR / "firmware" / "esp32_main" / "data").resolve(),
    ]
    for root in allowed_roots:
        candidate = (root / filename).resolve()
        try:
            candidate.relative_to(root)
        except ValueError:
            continue
        if candidate.is_file():
            return candidate
    return None


@app.after_request
def add_cors_headers(response):
    response.headers["Access-Control-Allow-Origin"] = "*"
    response.headers["Access-Control-Allow-Headers"] = "Content-Type, Authorization, X-Requested-With"
    response.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
    response.headers["Access-Control-Expose-Headers"] = "X-Transcript, X-Reply, X-Wake-Detected"
    return response


# ------------------------------------------------------- optional access policy
# Both of these knobs were documented in .env.example for a long time and read by
# nothing, which is worse than absent: copying the template implied a protected
# gateway that was wide open. They are implemented here, and both stay OFF unless
# a real value is set, so upgrading the gateway cannot break a working install.
#
# Routes that spend money or expose something private. Listed explicitly rather
# than "everything not exempt" so that adding a route forces a decision instead of
# silently shipping it unprotected - test_edge_server.py fails if a route is in
# neither list.
PROTECTED_ROUTES = frozenset({
    "/api/chat",
    "/api/llm",
    "/api/transcribe",
    "/api/voice",
    "/api/listen",
    "/api/tts",
    "/api/upload-frame",
    "/api/latest-frame",
    "/latest_frame",
    "/analyse",
})


def _gateway_token() -> str:
    """The configured bearer token, or "" when the gateway is open."""
    return _configured_key("BLINDSIGHT_API_TOKEN")


# Below this, a token is guessable on a network where anyone can send requests as
# fast as the gateway answers them. 16 random characters is already far past
# guessing; the point of the warning is the human-chosen "blindsight" case.
MIN_TOKEN_CHARS = 16


def token_strength_problem(token: str) -> str:
    """Why this token is weak, or "" when it is not.

    Reported at startup only, never on a route: /health is public, so a strength
    verdict there would tell an attacker how hard to try.
    """
    if token and len(token) < MIN_TOKEN_CHARS:
        return (
            f"BLINDSIGHT_API_TOKEN is only {len(token)} characters, which is "
            f"short enough to guess on a local network. Generate one with: "
            f"python3 -c \"import secrets; "
            f"print(secrets.token_urlsafe(24))\""
        )
    return ""


def _rate_limit_per_minute() -> int:
    """POSTs allowed per minute per caller, or 0 when limiting is off."""
    raw = (os.getenv("BLINDSIGHT_CHAT_RATE_LIMIT") or "").strip()
    if not raw or raw.lower() in KEY_PLACEHOLDERS:
        return 0
    try:
        value = int(raw)
    except ValueError:
        print(f"[policy] BLINDSIGHT_CHAT_RATE_LIMIT={raw!r} is not a number; "
              f"rate limiting stays off.", flush=True)
        return 0
    return value if value > 0 else 0


_RATE_WINDOW_SECONDS = 60.0
_rate_hits: dict[str, list[float]] = {}
_RATE_LOCK = threading.Lock()


def _rate_limited(bucket: str, limit: int) -> int:
    """Return seconds to wait if this bucket is over the limit, else 0."""
    now = time.time()
    with _RATE_LOCK:
        hits = [t for t in _rate_hits.get(bucket, ())
                if now - t < _RATE_WINDOW_SECONDS]
        if len(hits) >= limit:
            _rate_hits[bucket] = hits
            return max(1, int(_RATE_WINDOW_SECONDS - (now - hits[0])) + 1)
        hits.append(now)
        _rate_hits[bucket] = hits
        return 0


@app.before_request
def enforce_access_policy():
    """Apply the token and rate limit, when either is configured."""
    # A CORS preflight carries no credentials by design; blocking it would make the
    # browser report a network error rather than the real 401.
    if request.method == "OPTIONS":
        return None

    token = _gateway_token()
    if token and request.path in PROTECTED_ROUTES:
        supplied = request.headers.get("Authorization", "")
        if supplied.lower().startswith("bearer "):
            supplied = supplied[7:]
        if not supplied.strip():
            supplied = request.headers.get("X-BlindSight-Token", "")
        # compare_digest, not ==: a token check that short-circuits on the first
        # differing byte is measurable, and this guards a paid API key.
        #
        # Encoded to bytes first because compare_digest on two str raises
        # TypeError for any non-ASCII character. A token pasted with an accent or a
        # smart quote therefore turned every protected route into a 500 instead of
        # a 401 - the gateway looked configured and answered nothing. Bytes accept
        # the full range and keep the comparison constant-time.
        if not hmac.compare_digest(supplied.strip().encode("utf-8"),
                                   token.encode("utf-8")):
            return jsonify({
                "error": "gateway_auth_failed",
                "detail": (
                    "This gateway requires a token and the request did not carry the "
                    "right one. Set the same BLINDSIGHT_API_TOKEN in the app's "
                    "gateway settings, or unset it in the gateway's .env to leave "
                    "the gateway open."
                ),
            }), 401

    limit = _rate_limit_per_minute()
    # POSTs only. The camera view polls /api/latest-frame about 50 times a minute
    # and the status chip polls /api/health every 8 s, so a limit sized for chat
    # would break both. The knob is named CHAT_RATE_LIMIT; this matches its name.
    if limit and request.method == "POST":
        bucket = f"{request.remote_addr or 'unknown'}:{request.path}"
        retry_after = _rate_limited(bucket, limit)
        if retry_after:
            response = jsonify({
                "error": "rate_limited",
                "detail": (
                    f"This gateway allows {limit} requests a minute from one "
                    f"address. Try again in {retry_after} s."
                ),
                "retry_after_seconds": retry_after,
            })
            response.headers["Retry-After"] = str(retry_after)
            return response, 429

    return None


@app.route("/health", methods=["GET"])
@app.route("/api/health", methods=["GET"])
@app.route("/api/status", methods=["GET"])
def health():
    """Health check for edge reflex, Open.Jarvis voice assistant, and camera."""
    yolo_model = (SERVER_DIR / "models" / "yolov8n.onnx").is_file()
    mic_name = jarvis_assistant.mic_name if jarvis_assistant else "None"
    wake_words = jarvis_assistant.wake_words if jarvis_assistant else []

    return jsonify({
        "status": "healthy",
        "service": "BlindSight Open.Jarvis Local Edge Gateway",
        "voice_engine": "Open.Jarvis Audio Assistant",
        "tier1_edge_reflex": "ready" if yolo_model else "model_missing",
        "frame_age_seconds": _frame_age_seconds(),
        "vision_description_available": bool(last_vision_description),
        "tier2_voice_ai": "ready" if jarvis_assistant else "not_loaded",
        "wake_words": wake_words,
        "hardware_mic": mic_name,
        "mic_available": jarvis_assistant.mic_available if jarvis_assistant else False,
        "llm_brain": "Google Gemini (Multimodal Vision + Voice)" if _configured_key("GEMINI_API_KEY") else "Local Intent Router / Ollama",
        # A template placeholder is not an active key. bool(getenv(...)) reported
        # gemini_active: true for the "none" that both .env.example files ship, so
        # /health claimed a cloud brain the gateway could not use - the same shape
        # as every other fallback that became a spoken fact.
        "gemini_active": bool(_configured_key("GEMINI_API_KEY")),
        # The phone carries no model key any more, so whether this gateway can
        # answer on its behalf is something a caller needs to be able to see
        # rather than discover by getting a 503 mid-conversation.
        "groq_proxy_active": bool(_groq_key()),
        # Whether the gateway is protecting itself. A caller that can see this can
        # explain a 401 or a 429 instead of guessing, and an operator can confirm
        # the knob they set actually took effect.
        "auth_required": bool(_gateway_token()),
        "rate_limit_per_minute": _rate_limit_per_minute(),
        "stt": "Google STT / speech_recognition (free, no key)",
        "tts": "Microsoft Edge Neural TTS (en-GB-RyanNeural / hi-IN-SwaraNeural)",
        "cost": "₹0 / permanent free",
    })


@app.errorhandler(413)
def upload_too_large(_error):
    """Answer an oversized upload in JSON instead of Werkzeug's HTML page.

    A blind user's client reads the body, so a 413 must say plainly what was
    refused and why, not serve a web page.
    """
    return jsonify({
        "ok": False,
        "error": "upload_too_large",
        "detail": (
            f"That upload is larger than the {MAX_UPLOAD_BYTES // (1024 * 1024)} MB "
            "this gateway accepts. Nothing was stored or analysed."
        ),
    }), 413


@app.route("/api/voice", methods=["POST"])
def api_voice():
    """Full voice round-trip: raw audio bytes in -> audio response out.
    
    1. STT: Open.Jarvis converts WAV/audio into transcript.
    2. Intent / Reasoning: checks wake words, routes navigational & general questions.
    3. TTS: Edge-TTS generates neural audio stream.
    """
    audio_data = request.get_data()
    if not audio_data or len(audio_data) < 100:
        return Response(b"", status=400, mimetype="text/plain")

    # If companion app attached a camera frame from phone/laptop camera
    global last_frame_timestamp, last_vision_description
    cam_header = request.headers.get("X-Camera-Frame", "")
    if cam_header:
        try:
            if "," in cam_header:
                cam_header = cam_header.split(",", 1)[1]
            img_bytes = base64.b64decode(cam_header)
            if len(img_bytes) > 200:
                _store_frame(img_bytes)
        except Exception as e:
            print(f"Notice: companion camera frame decode: {e}")

    vision_ctx = last_vision_description if (time.time() - last_frame_timestamp < 45.0) else ""
    lang = request.args.get("lang", "en")

    if jarvis_assistant is not None:
        # One assistant, one conversation history: never run two turns at once.
        with ASSISTANT_LOCK:
            turn = jarvis_assistant.process_full_voice_turn(
                audio_data,
                vision_context=vision_ctx,
                lang=lang,
                play_local=False
            )
        audio_out = turn.get("audio_bytes", b"")
        if not audio_out:
            # The engine ran but produced no audio. Say so instead of returning
            # an empty 200 that the client would play as silence.
            return Response(b"", status=502, mimetype="text/plain")
        transcript = turn.get("transcript", "")
        reply = turn.get("reply", "")
        wake = turn.get("wake_detected", False)

        resp = Response(audio_out, mimetype="audio/mpeg")
        resp.headers["X-Transcript"] = quote(transcript)
        resp.headers["X-Reply"] = quote(reply)
        resp.headers["X-Wake-Detected"] = "1" if wake else "0"
        return resp

    # Honest failure: the voice engine never loaded, so nothing was understood.
    return Response(b"", status=503, mimetype="text/plain")


@app.route("/api/upload-frame", methods=["POST"])
def api_upload_frame():
    """Receives live camera frame from companion PWA or phone camera."""
    global last_frame_timestamp
    image_bytes = b""
    content_type = request.headers.get("Content-Type", "")

    if "application/json" in content_type:
        data = request.get_json(silent=True) or {}
        image_b64 = str(data.get("image", "")).strip()
        if "," in image_b64:
            image_b64 = image_b64.split(",", 1)[1]
        try:
            image_bytes = base64.b64decode(image_b64)
        except Exception as e:
            print(f"upload-frame b64decode notice: {e}")
    else:
        image_bytes = request.get_data()

    if _store_frame(image_bytes):
        return jsonify(ok=True, message="Frame stored successfully")

    return jsonify(ok=False, error="Invalid image data"), 400


@app.route("/api/chat", methods=["POST"])
def api_chat():
    """Text-based and multimodal AI query endpoint for PWA companion."""
    data = request.get_json(silent=True) or {}
    prompt = str(data.get("prompt", "")).strip()
    lang = str(data.get("lang", "en")).strip()
    image_b64 = str(data.get("image", "")).strip()

    if not prompt and not image_b64:
        return jsonify(error="missing prompt or image"), 400

    if not prompt:
        prompt = "describe what is in front of me"

    has_uploaded_image = False
    latest_file = LATEST_FRAME

    if image_b64:
        if "," in image_b64:
            image_b64 = image_b64.split(",", 1)[1]
        try:
            raw_img = base64.b64decode(image_b64)
            has_uploaded_image = _store_frame(raw_img)
        except Exception as e:
            print(f"[api_chat] Image base64 decode notice: {e}")

    # Check if this query is explicitly asking about visual surroundings / camera
    import re
    scene_patterns = [
        r"\bdescribe\b",
        r"\bwhat do you see\b",
        r"\bwhat('?s| is) in front\b",
        r"\bwhat('?s| is) (around|ahead)\b",
        r"\bwhat('?s| is) (in|on) (my|the) camera\b",
        r"\blook\b[^.?!]*\bcamera\b",
        r"\blook (ahead|around|at this|for me)\b",
        r"\b(can|could|would) you (see|look)\b",
        r"\bread (this|the label|the sign|text)\b",
        r"\bsamne kya hai\b",
        r"\baage kya hai\b",
        r"\bdryshya batao\b",
        r"\bphoto dekho\b",
        r"\btasveer dekho\b"
    ]
    prompt_low = prompt.lower()
    is_scene_query = any(re.search(pat, prompt_low) for pat in scene_patterns)
    # A caller that deliberately posted a frame is asking a visual question,
    # even when its wording is not one of the legacy trigger phrases. The web
    # client and Android both attach an image only after they decide to look.
    needs_vision = is_scene_query or has_uploaded_image

    global last_vision_description
    is_fresh_frame = (time.time() - last_frame_timestamp < 60.0)
    vision_ctx = last_vision_description if is_fresh_frame else ""

    # Never let a text-only answer pose as a camera description. Attach the
    # freshly uploaded frame whenever there is one; otherwise use the latest
    # fresh frame only for a visual question.
    if has_uploaded_image:
        frame_to_use = latest_file
    elif is_scene_query and is_fresh_frame:
        frame_to_use = latest_file
    else:
        frame_to_use = None

    engine_missing = jarvis_assistant is None
    if not engine_missing:
        # One assistant, one conversation history: never run two turns at once.
        with ASSISTANT_LOCK:
            reply = jarvis_assistant.route_command(
                prompt,
                image_path=frame_to_use,
                has_uploaded_image=has_uploaded_image,
                vision_context=vision_ctx,
                lang=lang,
                force_vision=needs_vision and frame_to_use is not None
            )
    else:
        # The old text claimed "obstacle sensors are monitoring your path", and
        # then reassured the user that the glasses would keep warning them on
        # their own. This gateway has no sensors attached and no way to know
        # whether any glasses are switched on, so both were false reassurance
        # about the one thing a blind pedestrian must not be misled about.
        reply = ("The local assistant engine is not loaded, so I cannot answer that. "
                 "I also cannot confirm anything about the path ahead.")

    # degraded is now a real signal: the brain is missing, or the user asked
    # about the scene and we had no frame to look at.
    degraded = engine_missing or (needs_vision and frame_to_use is None)
    if not reply or not str(reply).strip():
        reply = "I could not produce an answer. Please try again."
        degraded = True

    return jsonify({
        "reply": reply,
        "ok": not engine_missing,
        "image_attached": bool(frame_to_use),
        "degraded": degraded,
        "vision_available": bool(vision_ctx),
        "frame_age_seconds": _frame_age_seconds(),
        **_tts_fields(reply, lang),
    })


# --------------------------------------------------------------- Groq proxy
# The Android app used to carry a Groq API key in its own source, obfuscated by
# storing it backwards and calling .reversed() on it at runtime. That key shipped
# inside every APK the pipeline published, and the repository's own secret regex
# could not see it because the stored text does not look like a key. These two
# routes exist so a phone never needs one: the key stays in the gateway's
# environment, where it was already being read for transcription.
GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
GROQ_TRANSCRIBE_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
GROQ_TIMEOUT_SECONDS = 12.0
LLM_MODELS = ("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b")
VISION_MODELS = (
    "qwen/qwen3.8-27b",
    "meta-llama/llama-4-scout-17b-16e-instruct",
    "meta-llama/llama-4-maverick-17b-128e-instruct",
)
# A phone frame is normally a few hundred KB. 6 MB leaves room for a large one
# while keeping the base64 JSON body below MAX_CONTENT_LENGTH.
MAX_VISION_IMAGE_BYTES = 6 * 1024 * 1024


# Placeholders, not keys. Both .env.example templates ship them because an empty
# value breaks the Android build (the Gradle plugin inlines it raw into
# BuildConfig.java), and the phone filters them in
# CompanionRepository.buildConfigKey(). The gateway has to filter them too: a
# placeholder sent as a real Bearer token comes back from Groq as a 401 and
# reaches the user as 502 llm_failed, blaming the network for a missing key.
# Treated as not configured, the same request gets the honest 503 no_groq_key.
KEY_PLACEHOLDERS = ("", "none", "default")


def _configured_key(name: str) -> str:
    """Return the env value only if it is a real key, not a template placeholder."""
    value = os.getenv(name, "").strip()
    return "" if value.lower() in KEY_PLACEHOLDERS else value


def _groq_key() -> str:
    return _configured_key("GROQ_API_KEY")


def _import_requests():
    """Return the requests module, or None when the gateway does not have it.

    Both proxy routes import requests only once there is something to send, so a
    gateway with no key can still answer 503 on a machine where the library is
    missing. The other half of that case was unhandled: a gateway that HAS a key
    and is missing the library raised ModuleNotFoundError out of the route, which
    Flask turns into a 500 whose body says nothing usable and which a caller
    cannot distinguish from a crash. It is a missing dependency, so say that.
    """
    try:
        import requests
        return requests
    except ImportError:
        return None


def _missing_requests_response():
    return jsonify({
        "error": "gateway_missing_requests",
        "detail": (
            "The gateway has a GROQ_API_KEY but the Python requests library is "
            "not installed, so it cannot reach the model. On the Pi, run: "
            "pip install -r edge_server/requirements.txt"
        ),
    }), 503


def _decode_vision_image(value) -> tuple[str, str] | None:
    """Validate a JPEG/PNG data URL or raw base64 string.

    Returns (mime, base64) or None when no image was supplied. The gateway must
    not forward arbitrary data to a provider as an image, so the bytes are
    decoded and checked for a real JPEG/PNG signature before re-encoding.
    """
    if value is None or value == "":
        return None
    if not isinstance(value, str):
        raise ValueError("image must be a base64 string")

    payload = value.strip()
    mime = "image/jpeg"
    if payload.startswith("data:"):
        header, separator, payload = payload.partition(",")
        if not separator or ";base64" not in header.lower():
            raise ValueError("image data URL must be base64 encoded")
        mime = header[5:].split(";", 1)[0].strip().lower()
        if mime not in ("image/jpeg", "image/png"):
            raise ValueError("only JPEG and PNG images are supported")

    compact = "".join(payload.split())
    if not compact:
        raise ValueError("image is empty")
    # Reject an obviously oversized payload before allocating the decoded copy.
    if len(compact) > ((MAX_VISION_IMAGE_BYTES + 2) // 3) * 4 + 16:
        raise OverflowError("image is larger than the 6 MB vision ceiling")
    try:
        raw = base64.b64decode(compact, validate=True)
    except Exception as exc:
        raise ValueError("image is not valid base64") from exc
    if len(raw) > MAX_VISION_IMAGE_BYTES:
        raise OverflowError("image is larger than the 6 MB vision ceiling")
    if raw.startswith(b"\xff\xd8\xff"):
        mime = "image/jpeg"
    elif raw.startswith(b"\x89PNG\r\n\x1a\n"):
        mime = "image/png"
    else:
        raise ValueError("image bytes are not JPEG or PNG")
    return mime, base64.b64encode(raw).decode("ascii")


VISION_LANGUAGE_NAMES = {
    "en": "English",
    "hi": "Hindi",
    "pa": "Punjabi",
    "bn": "Bengali",
}


def _gemini_key() -> str:
    return _configured_key("GEMINI_API_KEY")


def _vision_system_instruction(lang: str) -> str:
    """The same blind-first wording the phone used when it called a provider.

    Keeping it here is what lets the APK drop its own copy of the API key: the
    gateway owns both the credential and the safety-critical prompt, while the
    user still gets the answer in the language selected in the app.
    """
    language = VISION_LANGUAGE_NAMES.get(lang, "English")
    return (
        "You are BlindSight, the dedicated AI visual guide and eyes for a blind "
        "user. Describe only what is physically visible in the supplied camera "
        "frame. Use one or two concise spoken sentences, under 30 words, with "
        "direct anchors such as 'Directly ahead', 'On your left' and 'On your "
        "right'. Say whether the path is CLEAR or BLOCKED and name immediate "
        "obstacles or hazards. Never use clock positions, never mention a white "
        "cane, and never invent anything you cannot see. Always answer in "
        f"{language}."
    )


def _vision_provider_order() -> list[str]:
    configured = {
        "gemini": bool(_gemini_key()),
        "groq": bool(_groq_key()),
    }
    order = [name for name in ("gemini", "groq") if configured[name]]
    preferred = os.getenv("BLINDSIGHT_AI_PROVIDER", "").strip().lower()
    if preferred in order:
        order.remove(preferred)
        order.insert(0, preferred)
    return order


def _groq_vision_reply(prompt: str, lang: str, mime: str, encoded: str,
                       model: str = "") -> tuple[str, str] | None:
    """Ask Groq's multimodal chat API. The key never leaves this process."""
    requests = _import_requests()
    if requests is None:
        return None
    models = [model] if model in VISION_MODELS else []
    models += [m for m in VISION_MODELS if m not in models]
    for candidate in models:
        try:
            resp = requests.post(
                GROQ_CHAT_URL,
                headers={
                    "Authorization": "Bearer " + _groq_key(),
                    "Content-Type": "application/json",
                    "User-Agent": "BlindSight-Gateway/1.0",
                },
                json={
                    "model": candidate,
                    "messages": [
                        {"role": "system", "content": _vision_system_instruction(lang)},
                        {"role": "user", "content": [
                            {"type": "text", "text": prompt},
                            {"type": "image_url", "image_url": {
                                "url": f"data:{mime};base64,{encoded}",
                            }},
                        ]},
                    ],
                    "temperature": 0.2,
                    "max_tokens": 220,
                },
                timeout=10.0,
            )
        except requests.RequestException:
            continue
        if resp.status_code != 200:
            continue
        try:
            choices = resp.json().get("choices") or []
            content = str((choices[0].get("message") or {}).get("content", "")).strip()
        except (ValueError, AttributeError, IndexError):
            content = ""
        if content:
            return content, candidate
    return None


def _gemini_vision_reply(prompt: str, lang: str, mime: str, encoded: str,
                         model: str = "") -> tuple[str, str] | None:
    """Ask Gemini with the frame in inline_data, never a URL query key."""
    requests = _import_requests()
    if requests is None:
        return None
    configured_models = [
        model,
        os.getenv("GEMINI_MODEL", "").strip(),
        "gemini-3.5-flash",
        "gemini-3.8-flash",
        "gemini-3.7-flash",
        "gemini-3.6-flash",
        "gemini-2.5-flash",
        "gemini-flash-latest",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash",
        "gemini-1.5-flash",
    ]
    seen = set()
    models = [m for m in configured_models if m and not (m in seen or seen.add(m))]
    for candidate in models:
        generation_config = {"temperature": 0.2, "maxOutputTokens": 220}
        if "2.5" in candidate or "3." in candidate:
            # Keep hidden reasoning from consuming the user's whole answer.
            generation_config["thinkingConfig"] = {"thinkingBudget": 0}
        payload = {
            "contents": [{"parts": [
                {"text": f"{_vision_system_instruction(lang)}\n\nUser: {prompt}"},
                {"inline_data": {"mime_type": mime, "data": encoded}},
            ]}],
            "generationConfig": generation_config,
        }
        try:
            resp = requests.post(
                "https://generativelanguage.googleapis.com/v1beta/models/"
                f"{quote(candidate, safe='')}:generateContent",
                headers={
                    "Content-Type": "application/json",
                    "Accept": "application/json",
                    "User-Agent": "BlindSight-Gateway/1.0",
                    "x-goog-api-key": _gemini_key(),
                },
                json=payload,
                timeout=10.0,
            )
        except requests.RequestException:
            continue
        if resp.status_code != 200:
            continue
        try:
            candidates = resp.json().get("candidates") or []
            parts = (candidates[0].get("content") or {}).get("parts") or []
            content = " ".join(
                str(part.get("text", "")).strip()
                for part in parts if str(part.get("text", "")).strip()
            ).strip()
        except (ValueError, AttributeError, IndexError):
            content = ""
        if content:
            return content, candidate
    return None


def _gateway_vision_reply(prompt: str, lang: str, mime: str, encoded: str,
                          model: str = "") -> tuple[str, str, str] | None:
    """Return (reply, model, provider) for a frame, or None.

    This is the keyless phone's vision path: whichever provider the gateway has
    configured is asked with its credential. The response is never proxied, so
    no provider error body can leak into the app's speech.
    """
    for provider in _vision_provider_order():
        if provider == "gemini":
            result = _gemini_vision_reply(prompt, lang, mime, encoded, model)
        else:
            result = _groq_vision_reply(prompt, lang, mime, encoded, model)
        if result is not None:
            content, used_model = result
            return content, used_model, provider
    return None


@app.route("/api/llm", methods=["POST"])
def api_llm():
    """Forward text or a camera frame to Groq. The key stays on this machine.

    The request body carries the system prompt, the recent turns and the new
    prompt, so the phone keeps deciding what BlindSight is like and the gateway
    only holds the credential. An optional image turns this into the vision
    path; without one it is the same text proxy as before. The response mirrors
    Groq's own shape, so the caller parses choices[0].message.content exactly
    as it already did.
    """
    data = request.get_json(silent=True) or {}
    system = str(data.get("system", "")).strip()
    prompt = str(data.get("prompt", "")).strip()
    history = data.get("history") or []
    if not isinstance(history, list):
        history = []
    model = str(data.get("model", "")).strip()
    lang = str(data.get("lang", "en")).strip().lower().split("-")[0]
    if lang not in VISION_LANGUAGE_NAMES:
        lang = "en"

    if not prompt:
        return jsonify({"error": "missing prompt"}), 400
    # Validate the request before reporting on the credentials: a caller whose
    # prompt is too large should be told that, whatever the gateway has in .env.
    if len(prompt) > 4000 or len(system) > 12000:
        return jsonify({"error": "prompt too long"}), 413
    try:
        vision_image = _decode_vision_image(data.get("image"))
    except OverflowError:
        return jsonify({"error": "image_too_large"}), 413
    except ValueError as exc:
        return jsonify({"error": "invalid_image", "detail": str(exc)}), 400
    has_vision = vision_image is not None
    if has_vision:
        if not _vision_provider_order():
            return jsonify({
                "error": "no_groq_key",
                "detail": ("The gateway has no provider key, so it cannot analyse "
                           "the camera frame for you. Set GROQ_API_KEY or "
                           "GEMINI_API_KEY in the gateway's .env."),
            }), 503
        if _import_requests() is None:
            return _missing_requests_response()
        mime, encoded = vision_image
        vision = _gateway_vision_reply(prompt, lang, mime, encoded, model)
        if vision is None:
            return jsonify({
                "error": "llm_failed",
                "detail": "No vision provider accepted the camera frame.",
            }), 502
        content, used_model, provider = vision
        return jsonify({
            "choices": [{"message": {"role": "assistant", "content": content}}],
            "model": used_model,
            "provider": provider,
            "proxied": True,
            "image_attached": True,
        })
    if not _groq_key():
        # Say what is actually wrong. A 500 here would send someone looking for
        # a network fault when the real fix is one line in the gateway's .env.
        return jsonify({
            "error": "no_groq_key",
            "detail": ("The gateway has no GROQ_API_KEY, so it cannot ask the model "
                       "for you. Set it in the gateway's .env, or enter your own key "
                       "in the app's settings."),
        }), 503

    messages = []
    if system:
        messages.append({"role": "system", "content": system})
    for turn in history[-8:]:
        if not isinstance(turn, dict):
            continue
        role = turn.get("role")
        content = str(turn.get("content", "")).strip()
        if role in ("user", "assistant") and content:
            messages.append({"role": role, "content": content})
    user_content = prompt
    messages.append({"role": "user", "content": user_content})

    # Imported this late on purpose. `requests` is a jarvis_voice dependency, not
    # a server.py one, and a gateway with no key configured must still be able to
    # answer 503 on a machine where it is not installed.
    requests = _import_requests()
    if requests is None:
        return _missing_requests_response()

    models = [model] if model in LLM_MODELS else list(LLM_MODELS)
    last_error = "no reply"
    for candidate in models:
        try:
            resp = requests.post(
                GROQ_CHAT_URL,
                headers={
                    "Authorization": "Bearer " + _groq_key(),
                    "Content-Type": "application/json",
                    "User-Agent": "BlindSight-Gateway/1.0",
                },
                json={
                    "model": candidate,
                    "messages": messages,
                    "temperature": 0.7,
                    "max_tokens": 600,
                },
                timeout=GROQ_TIMEOUT_SECONDS,
            )
        except requests.RequestException as exc:
            last_error = "could not reach Groq: " + str(exc)
            continue
        if resp.status_code != 200:
            last_error = "Groq answered " + str(resp.status_code)
            continue
        try:
            choices = resp.json().get("choices") or []
            content = str((choices[0].get("message") or {}).get("content", "")).strip()
        except (ValueError, AttributeError, IndexError):
            content = ""
        if content:
            return jsonify({
                "choices": [{"message": {"role": "assistant", "content": content}}],
                "model": candidate,
                "proxied": True,
                "image_attached": False,
            })
        last_error = "Groq returned an empty reply"

    # The caller falls back to its own offline answers on any non-200, so this
    # must not look like success.
    return jsonify({"error": "llm_failed", "detail": last_error}), 502


@app.route("/api/transcribe", methods=["POST"])
def api_transcribe():
    """Speech to text on the gateway, so the phone needs no key of its own.

    Raw WAV bytes in the body, language from the query string.
    """
    audio = request.get_data()
    if not audio or len(audio) < 400:
        return jsonify({"error": "no usable audio in the request body"}), 400
    if len(audio) > 12 * 1024 * 1024:
        return jsonify({"error": "audio larger than the 12 MB ceiling"}), 413
    if not _groq_key():
        return jsonify({
            "error": "no_groq_key",
            "detail": "The gateway has no GROQ_API_KEY, so it cannot transcribe for you.",
        }), 503

    # see /api/llm: only needed once there is something to send
    requests = _import_requests()
    if requests is None:
        return _missing_requests_response()

    lang = str(request.args.get("lang", "")).strip()
    form = {"model": "whisper-large-v3-turbo", "response_format": "json"}
    if lang and not lang.lower().startswith("auto"):
        form["language"] = lang.split("-")[0]

    try:
        resp = requests.post(
            GROQ_TRANSCRIBE_URL,
            headers={
                "Authorization": "Bearer " + _groq_key(),
                "Accept": "application/json",
                "User-Agent": "BlindSight-Gateway/1.0",
            },
            files={"file": ("speech.wav", audio, "audio/wav")},
            data=form,
            timeout=GROQ_TIMEOUT_SECONDS,
        )
    except requests.RequestException as exc:
        return jsonify({"error": "could not reach Groq", "detail": str(exc)}), 502
    if resp.status_code != 200:
        return jsonify({"error": "Groq answered " + str(resp.status_code)}), 502
    try:
        text = str(resp.json().get("text", "")).strip()
    except ValueError:
        text = ""
    if not text:
        # An empty transcription is a real result, not a failure: the caller
        # decides what to do with silence, and must not be handed an error it
        # would report as "I could not hear you".
        return jsonify({"text": "", "empty": True, "proxied": True})
    return jsonify({"text": text, "empty": False, "proxied": True})


@app.route("/api/tts", methods=["GET", "POST"])
def api_tts():
    """Text-to-speech audio streaming endpoint."""
    if request.method == "POST":
        data = request.get_json(silent=True) or {}
        text = str(data.get("text", "")).strip()
        lang = str(data.get("lang", "en")).strip()
        voice = str(data.get("voice", "")).strip()
    else:
        text = str(request.args.get("text", "")).strip()
        lang = str(request.args.get("lang", "en")).strip()
        voice = str(request.args.get("voice", "")).strip()

    if not text:
        return jsonify(error="missing text"), 400

    if jarvis_assistant is not None:
        audio_bytes = jarvis_assistant.text_to_speech(text, lang=lang, voice_override=voice)
        return Response(audio_bytes, mimetype="audio/mpeg")

    return jsonify(error="TTS unavailable"), 500


@app.route("/api/listen", methods=["POST", "GET"])
def api_listen_mic():
    """Triggers live hardware microphone listening on the host PC / Pi.
    
    Records 3.5s of audio, transcribes, routes the command, and returns the result.
    """
    if jarvis_assistant is None or not jarvis_assistant.mic_available:
        return jsonify(error="Hardware microphone unavailable", ok=False), 503

    global last_vision_description
    vision_ctx = last_vision_description if (time.time() - last_frame_timestamp < 45.0) else ""
    lang = request.args.get("lang", "en")

    # Record from hardware mic. There is exactly one microphone, so two
    # overlapping /api/listen calls used to record over each other and both
    # transcriptions came back garbled.
    with MIC_LOCK:
        audio_raw = jarvis_assistant.record_mic_audio(duration=3.5)
    if not audio_raw:
        return jsonify(error="Failed to record audio", ok=False), 500

    with ASSISTANT_LOCK:
        turn = jarvis_assistant.process_full_voice_turn(
            audio_raw,
            vision_context=vision_ctx,
            lang=lang,
            play_local=True  # also speak out PC speakers
        )

    return jsonify({
        "ok": True,
        "transcript": turn.get("transcript", ""),
        "reply": turn.get("reply", ""),
        "wake_detected": turn.get("wake_detected", False),
        **_tts_fields(turn.get("reply", ""), lang),
    })


@app.route("/analyse", methods=["POST"])
def analyse_frame():
    """Receives camera frame from ESP32-CAM (multipart/form-data or raw bytes) and runs obstacle detection."""
    global last_vision_description, last_frame_timestamp

    image_data = None
    if "image" in request.files:
        image_data = request.files["image"].read()
    elif "file" in request.files:
        image_data = request.files["file"].read()
    else:
        raw = request.get_data()
        if raw.startswith(b"{") and b"image" in raw:
            try:
                data = json.loads(raw.decode("utf-8", errors="ignore"))
                img_val = data.get("image", "")
                if "," in img_val:
                    img_val = img_val.split(",", 1)[1]
                image_data = base64.b64decode(img_val)
            except Exception:
                image_data = raw
        else:
            image_data = raw

    if not image_data or len(image_data) < 200:
        return jsonify(error="Empty image payload"), 400

    try:
        if not _store_frame(image_data):
            return jsonify({
                "success": False,
                "error": "frame could not be stored",
                "instruction": VISION_FAILED,
                "detections": 0,
                "audio_url": "/audio/careful.wav",
                "degraded": True
            })

        model_path = vision_ai.get_model_path() if vision_ai is not None else None
        if not model_path:
            # No model on this Pi: we know NOTHING about the scene. The previous
            # code answered "Path ahead appears clear." with success=True, which
            # is exactly the optimistic failure a mobility aid must never make.
            last_vision_description = ""
            return jsonify({
                "success": False,
                "error": "vision model not installed",
                "instruction": VISION_UNAVAILABLE,
                "detections": 0,
                "audio_url": "/audio/careful.wav",
                "degraded": True
            })

        stats = {}
        detections = vision_ai.run_inference(LATEST_FRAME, model_path, stats)
        instruction = vision_ai.generate_sentence(detections)
        last_vision_description = instruction

        # The clip is chosen from the detections, not from words in the spoken
        # sentence. Searching the prose inverted the direction whenever the
        # hazard was to one side: "Chair on your left. Path ahead is clear."
        # matched "left" and played "Obstacle ahead. Move left.", steering the
        # user into the chair. left.wav/right.wav name the side to MOVE to.
        audio_file = vision_ai.AUDIO_CLIP_FOR[vision_ai.decide_audio(detections)]

        return jsonify({
            "success": True,
            "instruction": instruction,
            "detections": len(detections),
            "audio_url": audio_file,
            "degraded": False,
            "model": os.path.basename(str(model_path))
        })
    except Exception as e:
        # Inference CRASHED. success must be False and the clip must be the
        # cautious one: an unknown scene is never announced as clear.
        # (This branch used to reply success=True + "Path ahead appears clear."
        #  and it was reached on EVERY json-bodied post because `json` was never
        #  imported - a NameError masquerading as a safe path.)
        print(f"Vision inference error: {e}")
        last_vision_description = ""
        return jsonify({
            "success": False,
            "error": str(e),
            "instruction": VISION_FAILED,
            "detections": 0,
            "audio_url": "/audio/careful.wav",
            "degraded": True
        })


@app.route("/api/latest-frame", methods=["GET"])
@app.route("/latest_frame", methods=["GET"])
def latest_frame():
    """Serves the latest camera frame captured by the smart glasses."""
    if LATEST_FRAME.is_file():
        resp = send_file(LATEST_FRAME, mimetype="image/jpeg", max_age=0)
        resp.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
        resp.headers["Access-Control-Allow-Origin"] = "*"
        resp.headers["X-Frame-Age-Seconds"] = str(_frame_age_seconds())
        return resp
    return jsonify(error="No frame captured yet", frame_age_seconds=-1.0), 404


@app.route("/audio/<path:filename>", methods=["GET"])
def get_audio_clip(filename):
    """Serves 16-bit PCM WAV audio clips for ESP32 I2S DAC playback."""
    file_path = _safe_clip_path(filename)
    if file_path is not None:
        resp = send_file(file_path, mimetype="audio/wav")
        resp.headers["Access-Control-Allow-Origin"] = "*"
        return resp
    return jsonify(error="Audio clip not found"), 404


@app.route("/BlindSight.apk", methods=["GET"])
@app.route("/BlindSight-v1.0.0.apk", methods=["GET"])
@app.route("/BlindSight-testing.apk", methods=["GET"])
@app.route("/download/apk", methods=["GET"])
def download_apk():
    """Serves the compiled Android APK with strict package MIME headers."""
    # CI refreshes BlindSight-testing.apk on every main build, so that file is
    # the NEWEST build. The old code preferred the frozen v1.0.0 file first,
    # which meant "download the app" handed out a stale binary.
    candidates = [
        ROOT_DIR / "public" / "BlindSight-testing.apk",
        ROOT_DIR / "public" / "BlindSight-v1.0.0.apk",
        ROOT_DIR / "BlindSight-testing.apk",
        ROOT_DIR / "BlindSight-v1.0.0.apk",
    ]
    apk_path = next((c for c in candidates if c.is_file()), None)
    if apk_path is None:
        return jsonify(error="APK file not found on server"), 404

    return send_file(
        str(apk_path),
        mimetype="application/vnd.android.package-archive",
        as_attachment=True,
        download_name=apk_path.name
    )


def announce_access_policy() -> None:
    """Say out loud what the gateway is and is not protecting.

    Printed on every start, including under gunicorn, because an open gateway on a
    home network holds a paid API key and keeps the frames people send it. The
    warning is not a substitute for the token - it is here so that leaving it off
    is a choice someone made rather than a default nobody noticed.
    """
    token = _gateway_token()
    limit = _rate_limit_per_minute()
    weak = token_strength_problem(token)
    if token and limit and not weak:
        print(f"[policy] token auth ON for {len(PROTECTED_ROUTES)} routes; "
              f"rate limit {limit}/min per address.", flush=True)
        return
    print("[policy] WARNING: this gateway is not fully protected.", flush=True)
    if not token:
        print("[policy]   no BLINDSIGHT_API_TOKEN - any device that can reach it "
              "can call every route and spend the GROQ_API_KEY it holds.", flush=True)
    if not limit:
        print("[policy]   no BLINDSIGHT_CHAT_RATE_LIMIT - nothing caps how often "
              "one device may ask.", flush=True)
    if weak:
        print(f"[policy]   {weak}", flush=True)
    # The token is never printed, here or anywhere else: this banner goes to the
    # journal, and a credential in a log is a credential anyone with the log can
    # read. Its length is the most that is ever said about it.
    print("[policy]   Both are off by default so an upgrade cannot break a working "
          "install. Set them in edge_server/.env to turn them on.", flush=True)


def start_voice_listener() -> None:
    """Keep gateway microphone activation request-triggered, not wake-word driven.

    The old implementation started a background loop that listened continuously
    for "Hey BlindSight". That caused unwanted recognizer restarts and meant a
    gateway microphone could open without the user asking. Both entry points now
    call this function only to state the policy. An explicit POST to /api/listen
    remains the way to capture one utterance on demand.

    Shared by both entry points so a future change cannot make the development
    server and gunicorn behave differently.
    """
    print("[Server] Continuous wake-word listening is disabled; "
          "microphone capture is tap/request-triggered only.", flush=True)


if __name__ == "__main__":
    port = int(os.getenv("PORT", "5000"))
    print(f"Starting BlindSight AI Gateway on http://0.0.0.0:{port}")
    announce_access_policy()
    start_voice_listener()
    # Flask's own server. Fine for a bench test; wsgi.py is the production entry
    # point and blindsight-voice.service uses it.
    app.run(host="0.0.0.0", port=port, debug=False)
