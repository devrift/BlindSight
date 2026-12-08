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

import io
import base64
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

# Import offline Piper / espeak fallback TTS
try:
    import voice_ai
except ImportError:
    voice_ai = None

app = Flask(__name__)

# Thread-safe system state
_state_lock = threading.Lock()
last_vision_description = "Path ahead appears clear."
last_frame_timestamp = 0.0


def _is_valid_image_bytes(data: bytes) -> bool:
    """Validate that payload has a non-empty JPEG (SOI 0xFF 0xD8) or PNG header."""
    if not data or len(data) < 200:
        return False
    return (data[:2] == b"\xff\xd8") or (data[:4] == b"\x89PNG")


def _write_latest_frame(image_bytes: bytes) -> bool:
    """Atomically write latest.jpg so concurrent readers never see torn frames."""
    if not _is_valid_image_bytes(image_bytes):
        return False
    latest_path = RUNTIME_DIR / "latest.jpg"
    fd, tmp_name = tempfile.mkstemp(prefix="latest_", suffix=".tmp", dir=str(RUNTIME_DIR))
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(image_bytes)
        os.replace(tmp_name, latest_path)
        return True
    except Exception:
        try:
            os.unlink(tmp_name)
        except Exception:
            pass
        return False


@app.after_request
def add_cors_headers(response):
    response.headers["Access-Control-Allow-Origin"] = "*"
    response.headers["Access-Control-Allow-Headers"] = "Content-Type, Authorization, X-Requested-With"
    response.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
    response.headers["Access-Control-Expose-Headers"] = "X-Transcript, X-Reply, X-Wake-Detected"
    return response


@app.route("/health", methods=["GET"])
@app.route("/api/health", methods=["GET"])
@app.route("/api/status", methods=["GET"])
def health():
    """Health check for edge reflex, Open.Jarvis voice assistant, and camera."""
    yolo_model = (SERVER_DIR / "models" / "yolov8n.onnx").is_file()
    mic_name = jarvis_assistant.mic_name if jarvis_assistant else "None"
    wake_words = jarvis_assistant.wake_words if jarvis_assistant else []

    has_groq = bool(os.getenv("GROQ_API_KEY", "").strip())
    has_gemini = bool(os.getenv("GEMINI_API_KEY", "").strip())
    return jsonify({
        "status": "healthy",
        "service": "BlindSight Open.Jarvis Local Edge Gateway",
        "voice_engine": "Open.Jarvis Audio Assistant",
        "tier1_edge_reflex": "ready" if yolo_model else "cloud_vision_fallback",
        "tier2_voice_ai": "ready" if jarvis_assistant else "not_loaded",
        "wake_words": wake_words,
        "hardware_mic": mic_name,
        "mic_available": jarvis_assistant.mic_available if jarvis_assistant else False,
        "llm_brain": "Groq (gpt-oss-120b / qwen3.8-27b) + Gemini 3.5 Flash Lite" if (has_groq or has_gemini) else "Local Intent Router / Ollama",
        "groq_active": has_groq,
        "gemini_active": has_gemini,
        "stt": "Groq Whisper v3 Turbo / Google STT / Faster-Whisper",
        "tts": "Microsoft Edge Neural TTS / Piper / espeak-ng",
        "cost": "free",
    })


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
            if _write_latest_frame(img_bytes):
                with _state_lock:
                    last_frame_timestamp = time.time()
        except Exception as e:
            print(f"Notice: companion camera frame decode: {e}")

    vision_ctx = last_vision_description if (time.time() - last_frame_timestamp < 45.0) else ""
    lang = request.args.get("lang", "en")

    if jarvis_assistant is not None:
        turn = jarvis_assistant.process_full_voice_turn(
            audio_data,
            vision_context=vision_ctx,
            lang=lang,
            play_local=False
        )
        audio_out = turn.get("audio_bytes", b"")
        transcript = turn.get("transcript", "")
        reply = turn.get("reply", "")
        wake = turn.get("wake_detected", False)

        resp = Response(audio_out, mimetype="audio/mpeg")
        resp.headers["X-Transcript"] = quote(transcript)
        resp.headers["X-Reply"] = quote(reply)
        resp.headers["X-Wake-Detected"] = "1" if wake else "0"
        return resp

    return Response(b"", status=500, mimetype="text/plain")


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

    if _write_latest_frame(image_bytes):
        with _state_lock:
            last_frame_timestamp = time.time()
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

    global last_frame_timestamp
    has_uploaded_image = False
    latest_file = RUNTIME_DIR / "latest.jpg"

    if image_b64:
        if "," in image_b64:
            image_b64 = image_b64.split(",", 1)[1]
        try:
            raw_img = base64.b64decode(image_b64)
            if _write_latest_frame(raw_img):
                with _state_lock:
                    last_frame_timestamp = time.time()
                has_uploaded_image = True
        except Exception as e:
            print(f"[api_chat] Image base64 decode notice: {e}")

    # Check if this query is explicitly asking about visual surroundings / camera
    import re
    scene_patterns = [
        r"\bdescribe\b",
        r"\bwhat do you see\b",
        r"\bwhat('?s| is) in front\b",
        r"\bwhat('?s| is) (around|ahead)\b",
        r"\blook (ahead|around|at this|for me)\b",
        r"\bread (this|the label|the sign|text)\b",
        r"\bsamne kya hai\b",
        r"\baage kya hai\b",
        r"\bdryshya batao\b",
        r"\bphoto dekho\b",
        r"\btasveer dekho\b"
    ]
    prompt_low = prompt.lower()
    is_scene_query = any(re.search(pat, prompt_low) for pat in scene_patterns)

    global last_vision_description
    is_fresh_frame = (time.time() - last_frame_timestamp < 60.0)
    vision_ctx = last_vision_description if is_fresh_frame else ""

    # Attach frame when query asks to see OR whenever user explicitly uploaded an image
    if is_scene_query or has_uploaded_image:
        frame_to_use = latest_file if (has_uploaded_image or is_fresh_frame) else None
    else:
        frame_to_use = None

    if jarvis_assistant is not None:
        reply = jarvis_assistant.route_command(
            prompt,
            image_path=frame_to_use,
            has_uploaded_image=has_uploaded_image,
            vision_context=vision_ctx,
            lang=lang
        )
    else:
        reply = "BlindSight local companion active. Obstacle sensors are monitoring your path."

    return jsonify({
        "reply": reply,
        "ok": True,
        "image_attached": bool(frame_to_use),
        "degraded": False,
        "tts_url": f"/api/tts?text={quote(reply)}&lang={lang}"
    })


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
        if audio_bytes:
            return Response(audio_bytes, mimetype="audio/mpeg")

    if voice_ai is not None:
        wav_bytes = voice_ai.text_to_speech(text, language=lang[:2].lower() if lang else "en")
        if wav_bytes:
            return Response(wav_bytes, mimetype="audio/wav")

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

    # Record from hardware mic
    audio_raw = jarvis_assistant.record_mic_audio(duration=3.5)
    if not audio_raw:
        return jsonify(error="Failed to record audio", ok=False), 500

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
        "tts_url": f"/api/tts?text={quote(turn.get('reply', ''))}&lang={lang}"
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

    if not _is_valid_image_bytes(image_data):
        with _state_lock:
            last_vision_description = "Caution: Invalid camera image payload."
        return jsonify({
            "success": False,
            "instruction": "Caution: Invalid camera image payload. Proceed carefully.",
            "detections": 0,
            "audio_url": "/audio/careful.wav"
        })

    latest_path = RUNTIME_DIR / "latest.jpg"
    try:
        _write_latest_frame(image_data)
        with _state_lock:
            last_frame_timestamp = time.time()

        model_path = vision_ai.get_model_path() if vision_ai is not None else None
        if model_path is not None and vision_ai is not None:
            stats = {}
            detections = vision_ai.run_inference(latest_path, model_path, stats)
            orig_w, orig_h = 320.0, 240.0
            img_dim = str(stats.get("image", ""))
            if "x" in img_dim:
                try:
                    w_str, h_str = img_dim.split("x", 1)
                    orig_w, orig_h = float(w_str), float(h_str)
                except ValueError:
                    pass
            instruction = vision_ai.generate_sentence(detections, orig_w=orig_w, orig_h=orig_h)
            with _state_lock:
                last_vision_description = instruction

            ins_lower = instruction.lower()
            if "all paths obstructed" in ins_lower or (ins_lower.startswith("warning:") and "path clear on your" not in ins_lower):
                audio_file = "/audio/stop.wav"
            elif "path clear on your right" in ins_lower:
                audio_file = "/audio/right.wav"
            elif "path clear on your left" in ins_lower:
                audio_file = "/audio/left.wav"
            elif ins_lower.startswith("caution:") or ins_lower.startswith("warning:"):
                audio_file = "/audio/careful.wav"
            else:
                audio_file = "/audio/clear.wav"

            return jsonify({
                "success": True,
                "instruction": instruction,
                "detections": len(detections),
                "audio_url": audio_file
            })

        # Fallback to cloud vision (Groq qwen3.8-27b / Gemini 3.5 Flash Lite) if local ONNX weights are absent
        if jarvis_assistant is not None:
            cloud_desc = (
                jarvis_assistant.query_groq_vision("Describe obstacles and whether path ahead is clear or blocked.", latest_path)
                or jarvis_assistant.query_gemini("Describe obstacles and whether path ahead is clear or blocked.", image_path=latest_path, is_vision_query=True)
            )
            if cloud_desc:
                with _state_lock:
                    last_vision_description = cloud_desc
                low_desc = cloud_desc.lower()
                if "blocked" in low_desc or "stop" in low_desc:
                    audio_file = "/audio/stop.wav"
                elif "caution" in low_desc or "careful" in low_desc or "warning" in low_desc:
                    audio_file = "/audio/careful.wav"
                else:
                    audio_file = "/audio/clear.wav"
                return jsonify({
                    "success": True,
                    "instruction": cloud_desc,
                    "detections": 0,
                    "audio_url": audio_file
                })

        with _state_lock:
            last_vision_description = "Caution: Vision model not found."
        return jsonify({
            "success": False,
            "instruction": "Caution: Vision model not found. Proceed carefully.",
            "detections": 0,
            "audio_url": "/audio/careful.wav"
        })
    except Exception as e:
        print(f"Vision inference error: {e}")
        with _state_lock:
            last_vision_description = "Caution: Vision sensor error. Proceed carefully."
        return jsonify({
            "success": False,
            "instruction": "Caution: Vision sensor error. Proceed carefully.",
            "detections": 0,
            "audio_url": "/audio/careful.wav"
        })


@app.route("/api/latest-frame", methods=["GET"])
@app.route("/latest_frame", methods=["GET"])
def latest_frame():
    """Serves the latest camera frame captured by the smart glasses."""
    latest_path = RUNTIME_DIR / "latest.jpg"
    if latest_path.is_file():
        resp = send_file(latest_path, mimetype="image/jpeg", max_age=0)
        resp.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
        resp.headers["Access-Control-Allow-Origin"] = "*"
        return resp
    return jsonify(error="No frame captured yet"), 404


@app.route("/audio/<path:filename>", methods=["GET"])
def get_audio_clip(filename):
    """Serves 16-bit PCM WAV audio clips for ESP32 I2S DAC playback."""
    audio_dir = ROOT_DIR / "public" / "audio"
    file_path = audio_dir / filename
    if not file_path.is_file():
        file_path = ROOT_DIR / "firmware" / "esp32_main" / "data" / filename
    if file_path.is_file():
        resp = send_file(file_path, mimetype="audio/wav")
        resp.headers["Access-Control-Allow-Origin"] = "*"
        return resp
    return jsonify(error="Audio clip not found"), 404


@app.route("/BlindSight-v1.0.0.apk", methods=["GET"])
@app.route("/BlindSight-testing.apk", methods=["GET"])
@app.route("/download/apk", methods=["GET"])
def download_apk():
    """Serves the compiled Android APK with strict package MIME headers."""
    apk_path = ROOT_DIR / "public" / "BlindSight-v1.0.0.apk"
    if not apk_path.is_file():
        apk_path = ROOT_DIR / "public" / "BlindSight-testing.apk"
    if not apk_path.is_file():
        apk_path = ROOT_DIR / "BlindSight-v1.0.0.apk"
    if not apk_path.is_file():
        apk_path = ROOT_DIR / "BlindSight-testing.apk"
    if not apk_path.is_file():
        return jsonify(error="APK file not found on server"), 404

    return send_file(
        str(apk_path),
        mimetype="application/vnd.android.package-archive",
        as_attachment=True,
        download_name="BlindSight-v1.0.0.apk"
    )


if __name__ == "__main__":
    port = int(os.getenv("PORT", "5000"))
    print(f"Starting BlindSight AI Gateway on http://0.0.0.0:{port}")
    if jarvis_assistant is not None and jarvis_assistant.mic_available:
        print(f"[Server] Internal microphone listener active on {jarvis_assistant.mic_name}. Wake word: 'Hey BlindSight'")
        jarvis_assistant.start_background_mic_listener()
    app.run(host="0.0.0.0", port=port, debug=False)
