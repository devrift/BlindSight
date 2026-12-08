"""Same-origin AI endpoint for the public web app.

The browser must never hold a model-provider credential. It posts the question
(and, when the user asked for a scene description, the captured JPEG) here; this
function reads the key from Vercel's server-only environment and speaks to the
provider on the caller's behalf.

    browser / Android WebView  ->  /api/ai  ->  Gemini or Groq

The route is deliberately small and dependency-free:
  * GET reports whether a provider is configured, without naming the key;
  * POST returns {reply, provider, model, imageAttached};
  * no provider response body, URL, request header or exception is ever echoed
    to the client, because each can contain the credential or the user's image;
  * a frame is only reported as attached when it was actually sent to a
    vision-capable provider. A text-only answer to a visual request is refused
    by the client rather than spoken as a description of the path.

Environment (set in the Vercel dashboard, never in a VITE_ variable):
    GEMINI_API_KEY       enables Gemini text and vision
    GROQ_API_KEY         enables Groq text and vision fallback
    BLINDSIGHT_AI_PROVIDER=gemini|groq   optional provider preference
    GEMINI_MODEL / GROQ_MODEL / GROQ_VISION_MODEL   optional model overrides
"""

from __future__ import annotations

import base64
import binascii
import json
import os
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler

MAX_BODY_BYTES = 4_500_000
MAX_IMAGE_BYTES = 3_000_000
MAX_PROMPT_CHARS = 4_000
REQUEST_DEADLINE_SECONDS = 20.0
LANGUAGES = {
    "en": "English",
    "hi": "Hindi",
    "pa": "Punjabi",
    "bn": "Bengali",
}
PLACEHOLDERS = {"", "none", "default", "null", "changeme", "your_own_key"}


class ProviderFailure(Exception):
    """A provider failed without carrying any secret back to the client."""

    def __init__(self, status: int, code: str):
        super().__init__(code)
        self.status = status
        self.code = code


def _env_key(*names: str) -> str:
    for name in names:
        value = os.environ.get(name, "").strip()
        lowered = value.lower()
        if lowered in PLACEHOLDERS:
            continue
        if any(marker in lowered for marker in
               ("your_own_key", "your-key", "placeholder", "changeme")):
            continue
        return value
    return ""


def provider_keys() -> dict[str, str]:
    # Groq is first by default because its vision endpoint is the reliable
    # path for this deployment. The order is deliberate (a dict preserves it)
    # and BLINDSIGHT_AI_PROVIDER can still put Gemini first.
    return {
        "groq": _env_key("GROQ_API_KEY"),
        "gemini": _env_key("GEMINI_API_KEY"),
    }


def configured_providers() -> list[str]:
    return [name for name, key in provider_keys().items() if key]


def _provider_order() -> list[str]:
    configured = configured_providers()
    preferred = os.environ.get("BLINDSIGHT_AI_PROVIDER", "").strip().lower()
    if preferred in configured:
        return [preferred] + [p for p in configured if p != preferred]
    return configured


def _system_instruction(lang: str) -> str:
    language = LANGUAGES.get(lang, "English")
    unclear = (
        "माफ़ कीजिए, समझ नहीं आया। क्या आप दोबारा बोल सकते हैं?"
        if lang == "hi"
        else "Sorry, I'm not clear. Can you speak again?"
    )
    return f"""You are BlindSight, a warm, observant, and dependable visual guide for a visually impaired user.

LANGUAGE CONSISTENCY & RECOVERY:
- The user's active session language is strictly: {language}.
- ALWAYS respond strictly in {language}.
- NEVER translate or switch languages when user input is quiet, whispered, or muffled.
- If user input is muffled, completely ambiguous, or incomprehensible, say strictly:
  "{unclear}"
- Speak at a natural, lively conversational speed.
- Never lecture the user about language rules or list supported languages.
- Keep observations clear, spatial, and conversational. Describe immediate surroundings, distances, and visible text naturally.
- Absolutely no robotic lists, bullets, markdown asterisks, or emojis.
- Never claim to have seen an image that was not attached to the request.

APP CONTROL COMMAND TOKENS:
Append actions cleanly when requested:
- Pause playback and enter standby: [ACTION:PAUSE]
- Resume active conversation: [ACTION:RESUME]
- Open settings: [ACTION:GO_TO_SETTINGS]
- Return to home: [ACTION:GO_TO_HOME]
- Toggle flashlight: [ACTION:TORCH_ON] / [ACTION:TORCH_OFF]
- Switch lens: [ACTION:SWITCH_CAMERA]
- Read text: [ACTION:READ_TEXT]
- Walking navigation: [ACTION:NAVIGATE <destination>]
- Set Alarm: [ACTION:SET_ALARM:hour:minute:label]
- Set Timer: [ACTION:SET_TIMER:seconds:label]
- Make Call: [ACTION:CALL:number_or_name]
- Set Reminder: [ACTION:SET_REMINDER:text]
- Open App: [ACTION:OPEN_APP:name]"""


def _decode_image(image: object) -> tuple[str, bytes] | None:
    """Return (mime, bytes) only for a real, bounded image data URL."""
    if image in (None, ""):
        return None
    if not isinstance(image, str):
        raise ProviderFailure(400, "invalid_image")
    match = re.fullmatch(r"data:(image/(?:jpeg|png));base64,([A-Za-z0-9+/=\s]+)", image)
    if not match:
        raise ProviderFailure(400, "invalid_image")
    try:
        raw = base64.b64decode(match.group(2), validate=True)
    except (binascii.Error, ValueError):
        raise ProviderFailure(400, "invalid_image") from None
    if not raw or len(raw) > MAX_IMAGE_BYTES:
        raise ProviderFailure(413, "image_too_large")
    # The declared MIME type is not evidence of what was uploaded. Check the
    # container signature so the paid provider quota is never spent shipping
    # arbitrary bytes as if they were a camera frame.
    mime = match.group(1)
    if mime == "image/jpeg" and not raw.startswith(b"\xff\xd8\xff"):
        raise ProviderFailure(400, "invalid_image")
    if mime == "image/png" and not raw.startswith(b"\x89PNG\r\n\x1a\n"):
        raise ProviderFailure(400, "invalid_image")
    return mime, raw


def _post_json(url: str, payload: dict, headers: dict[str, str], timeout: float) -> dict:
    # A descriptive User-Agent is not optional for every provider. Groq's
    # edge rejects Python-urllib's default user agent with HTTP 403 before the
    # request reaches the model, which looks exactly like a bad API key.
    request_headers = {
        "Content-Type": "application/json",
        "Accept": "application/json",
        "User-Agent": "BlindSight-AI/1.5 (+https://blindsightai.vercel.app)",
        **headers,
    }
    request = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers=request_headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=max(0.5, timeout)) as response:
            return json.loads(response.read().decode("utf-8", errors="replace"))
    except urllib.error.HTTPError as exc:
        if exc.code == 429:
            raise ProviderFailure(429, "provider_rate_limited") from None
        if exc.code in (401, 403):
            raise ProviderFailure(503, "provider_auth_failed") from None
        raise ProviderFailure(502, "provider_failed") from None
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, OSError):
        raise ProviderFailure(502, "provider_unreachable") from None


def _gemini_reply(
    key: str,
    prompt: str,
    lang: str,
    image: tuple[str, bytes] | None,
    deadline: float,
) -> tuple[str, str]:
    models = [
        os.environ.get("GEMINI_MODEL", "").strip(),
        # Keep fallbacks current. The old 2.0/1.5 defaults were retired and
        # returned 404, so one model's temporary quota or outage became a total
        # vision outage even though the configured key was valid.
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
    seen: set[str] = set()
    parts: list[dict] = [{
        "text": f"{_system_instruction(lang)}\n\nUser Question: {prompt}",
    }]
    if image is not None:
        mime, raw = image
        parts.append({
            "inline_data": {
                "mime_type": mime,
                "data": base64.b64encode(raw).decode("ascii"),
            }
        })
    last_failure = ProviderFailure(502, "provider_failed")
    for model in models:
        if not model or model in seen:
            continue
        seen.add(model)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ProviderFailure(504, "provider_timeout")
        generation_config: dict[str, object] = {
            "temperature": 0.2,
            "maxOutputTokens": 220,
        }
        # Gemini 2.5+ can spend the entire small output budget on hidden
        # reasoning and leave a four-word answer. This app needs the spoken
        # sentence, not a long chain of thought.
        if "2.5" in model or "3." in model:
            generation_config["thinkingConfig"] = {"thinkingBudget": 0}
        payload = {
            "contents": [{"parts": parts}],
            "generationConfig": generation_config,
        }
        url = (
            "https://generativelanguage.googleapis.com/v1beta/models/"
            + urllib.parse.quote(model, safe="")
            + ":generateContent"
        )
        try:
            data = _post_json(
                url,
                payload,
                # The credential travels in a header, never in a URL query where
                # an exception or access log can capture it.
                {"x-goog-api-key": key},
                min(6.0, remaining),
            )
            candidates = data.get("candidates") or []
            texts = []
            for candidate in candidates[:1]:
                content = candidate.get("content") or {}
                for part in content.get("parts") or []:
                    text = part.get("text")
                    if isinstance(text, str) and text.strip():
                        texts.append(text.strip())
            if texts:
                return " ".join(texts).strip(), model
            last_failure = ProviderFailure(502, "provider_empty")
        except ProviderFailure as exc:
            last_failure = exc
            # A rate-limited or unavailable model is not the end of the
            # provider: another model may still have quota.
            continue
    raise last_failure


def _groq_reply(
    key: str,
    prompt: str,
    lang: str,
    image: tuple[str, bytes] | None,
    deadline: float,
) -> tuple[str, str]:
    configured_model = (
        os.environ.get("GROQ_VISION_MODEL", "").strip()
        if image is not None
        else os.environ.get("GROQ_MODEL", "").strip()
    )
    if image is not None:
        model_candidates = [
            configured_model,
            "qwen/qwen3.8-27b",
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "meta-llama/llama-4-maverick-17b-128e-instruct",
        ]
    else:
        model_candidates = [
            configured_model,
            "openai/gpt-oss-120b",
            "qwen/qwen3.8-27b",
            "openai/gpt-oss-20b",
        ]

    if image is None:
        user_content: object = prompt
    else:
        mime, raw = image
        encoded = base64.b64encode(raw).decode("ascii")
        user_content = [
            {"type": "text", "text": prompt},
            {"type": "image_url", "image_url": {"url": f"data:{mime};base64,{encoded}"}},
        ]

    seen: set[str] = set()
    last_failure = ProviderFailure(502, "provider_failed")
    for model in model_candidates:
        if not model or model in seen:
            continue
        seen.add(model)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ProviderFailure(504, "provider_timeout")
        payload = {
            "model": model,
            "messages": [
                {"role": "system", "content": _system_instruction(lang)},
                {"role": "user", "content": user_content},
            ],
            "temperature": 0.2,
            "max_tokens": 180,
        }
        try:
            data = _post_json(
                "https://api.groq.com/openai/v1/chat/completions",
                payload,
                {"Authorization": f"Bearer {key}"},
                min(7.0, remaining),
            )
            try:
                content = data["choices"][0]["message"]["content"]
            except (KeyError, IndexError, TypeError):
                raise ProviderFailure(502, "provider_empty") from None
            if not isinstance(content, str) or not content.strip():
                raise ProviderFailure(502, "provider_empty")
            return content.strip(), model
        except ProviderFailure as exc:
            last_failure = exc
            # Try the next configured model. In particular, a per-minute token
            # limit on one model must not hide an available vision fallback.
            continue
    raise last_failure


def answer(payload: dict) -> tuple[int, dict]:
    prompt = payload.get("prompt")
    if not isinstance(prompt, str) or not prompt.strip():
        return 400, {"error": "missing_prompt"}
    prompt = prompt.strip()
    if len(prompt) > MAX_PROMPT_CHARS:
        return 413, {"error": "prompt_too_long"}

    lang_value = payload.get("lang", "en")
    lang = lang_value if lang_value in LANGUAGES else "en"
    try:
        image = _decode_image(payload.get("image"))
    except ProviderFailure as exc:
        return exc.status, {"error": exc.code}

    order = _provider_order()
    if not order:
        return 503, {"error": "no_server_key"}
    if image is not None and not any(
        provider in order for provider in ("gemini", "groq")
    ):
        return 503, {"error": "no_vision_provider"}

    deadline = time.monotonic() + REQUEST_DEADLINE_SECONDS
    last_failure = ProviderFailure(503, "no_server_key")
    saw_rate_limit = False
    for provider in order:
        key = provider_keys().get(provider, "")
        if not key:
            continue
        try:
            if provider == "gemini":
                # Do not let one provider consume the whole request budget:
                # a configured Groq fallback still needs time to answer.
                gemini_deadline = min(deadline, time.monotonic() + 12.0)
                reply, model = _gemini_reply(key, prompt, lang, image, gemini_deadline)
            else:
                reply, model = _groq_reply(key, prompt, lang, image, deadline)
            return 200, {
                "reply": reply,
                "provider": provider,
                "model": model,
                "imageAttached": image is not None,
            }
        except ProviderFailure as exc:
            last_failure = exc
            if exc.status == 429:
                saw_rate_limit = True
            # Never stop after one provider's quota or outage. The whole point
            # of configuring both keys is that one can rescue the other.
            continue
    if saw_rate_limit:
        return 429, {"error": "provider_rate_limited"}
    return last_failure.status, {"error": last_failure.code}


class handler(BaseHTTPRequestHandler):
    server_version = "BlindSightAI/1.0"

    def _send_json(self, status: int, payload: dict) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _origin_allowed(self) -> bool:
        """Reject cross-site browser posts when an Origin header is present.

        CORS alone is not a spending control: a non-browser caller can ignore
        it. It does, however, stop another website from using a visitor's
        browser to consume the deployment's provider quota. Native clients do
        not send Origin and are unaffected.
        """
        origin = self.headers.get("Origin")
        if not origin:
            return True
        host = self.headers.get("Host", "")
        try:
            parsed = urllib.parse.urlparse(origin)
        except ValueError:
            return False
        return bool(host) and parsed.netloc == host

    def _health_response(self) -> tuple[int, dict]:
        providers = configured_providers()
        if not providers:
            return 503, {"ok": False, "error": "no_server_key"}
        return 200, {"ok": True, "providers": providers, "vision": True}

    def do_HEAD(self) -> None:
        # HEAD has the same status and headers as GET, without a body.
        self._send_json(*self._health_response())

    def do_GET(self) -> None:
        self._send_json(*self._health_response())

    def do_POST(self) -> None:
        if not self._origin_allowed():
            self._send_json(403, {"error": "cross_origin_denied"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send_json(400, {"error": "invalid_length"})
            return
        if length <= 0:
            self._send_json(400, {"error": "missing_body"})
            return
        if length > MAX_BODY_BYTES:
            self._send_json(413, {"error": "request_too_large"})
            return
        try:
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(400, {"error": "invalid_json"})
            return
        if not isinstance(payload, dict):
            self._send_json(400, {"error": "invalid_json"})
            return
        try:
            status, response = answer(payload)
        except Exception:  # noqa: BLE001 - never return an exception or secret
            status, response = 500, {"error": "ai_unavailable"}
        self._send_json(status, response)

    def do_OPTIONS(self) -> None:
        if not self._origin_allowed():
            self._send_json(403, {"error": "cross_origin_denied"})
            return
        self.send_response(204)
        self.send_header("Cache-Control", "no-store")
        self.end_headers()