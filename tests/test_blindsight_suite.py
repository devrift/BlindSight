"""End-to-end verification tests for BlindSight edge server and repo hygiene."""
from __future__ import annotations

import pathlib
import re
import sys
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
EDGE_DIR = REPO_ROOT / "edge_server"
if str(EDGE_DIR) not in sys.path:
    sys.path.insert(0, str(EDGE_DIR))

import jarvis_voice  # noqa: E402
import server  # noqa: E402
import voice_ai  # noqa: E402


class TestBlindSightEdgeServer(unittest.TestCase):
    def setUp(self):
        self.client = server.app.test_client()

    def test_health_endpoints(self):
        for route in ("/health", "/api/health", "/api/status"):
            resp = self.client.get(route)
            self.assertEqual(resp.status_code, 200)
            payload = resp.get_json()
            self.assertEqual(payload["status"], "healthy")

    def test_analyse_fails_closed_on_invalid_jpeg(self):
        resp = self.client.post("/analyse", data=b"corrupt-jpeg-payload-" * 20)
        self.assertEqual(resp.status_code, 200)
        payload = resp.get_json()
        self.assertFalse(payload["success"])
        self.assertEqual(payload["audio_url"], "/audio/careful.wav")

    def test_audio_clips_available(self):
        for clip in ("analysing.wav", "careful.wav", "clear.wav", "left.wav", "right.wav", "stop.wav"):
            resp = self.client.get(f"/audio/{clip}")
            self.assertEqual(resp.status_code, 200, f"Missing clip {clip}")
            self.assertTrue(len(resp.data) > 44)
            resp.close()

    def test_upload_and_latest_frame_roundtrip(self):
        fake_jpeg = b"\xff\xd8\xff\xe0" + (b"\x00" * 240) + b"\xff\xd9"
        up = self.client.post("/api/upload-frame", data=fake_jpeg)
        self.assertEqual(up.status_code, 200)
        self.assertTrue(up.get_json()["ok"])

        latest = self.client.get("/api/latest-frame")
        self.assertEqual(latest.status_code, 200)
        self.assertEqual(latest.data[:2], b"\xff\xd8")
        latest.close()

        # Corrupt frame upload must be rejected (400) without clobbering latest.jpg
        bad = self.client.post("/api/upload-frame", data=b"not-a-jpeg-" * 30)
        self.assertEqual(bad.status_code, 400)
        self.assertFalse(bad.get_json()["ok"])

    def test_chat_attaches_uploaded_image_for_general_prompts(self):
        import base64
        fake_jpeg = b"\xff\xd8\xff\xe0" + (b"\x00" * 240) + b"\xff\xd9"
        resp = self.client.post(
            "/api/chat",
            json={
                "prompt": "what color is this bottle?",
                "image": base64.b64encode(fake_jpeg).decode("ascii"),
                "lang": "en",
            },
        )
        self.assertEqual(resp.status_code, 200)
        payload = resp.get_json()
        self.assertTrue(payload["ok"])
        self.assertTrue(payload["image_attached"])

    def test_jarvis_word_boundaries(self):
        assistant = jarvis_voice.jarvis_assistant
        self.assertIsNotNone(assistant)
        # Ensure substrings like "day" inside "birthday" or "stop" inside "bus stop" do not misfire
        self.assertNotIn("Today is", assistant.route_command("tell me about my birthday", lang="en"))
        self.assertEqual(assistant.route_command("what time is it", lang="en")[:19], "The current time is")

    def test_silent_wav_header_valid(self):
        wav = voice_ai._generate_silent_wav()
        self.assertEqual(wav[:4], b"RIFF")
        self.assertEqual(wav[8:12], b"WAVE")

    def test_zero_emojis_in_runtime_code(self):
        emoji_re = re.compile(r"[\U0001F300-\U0001FAFF\u2600-\u27BF]")
        hits = []
        for root in ("app/src", "src", "edge_server"):
            for p in (REPO_ROOT / root).rglob("*"):
                if p.is_file() and p.suffix in {".kt", ".py", ".ts", ".tsx", ".xml"}:
                    text = p.read_text(encoding="utf-8", errors="ignore")
                    if emoji_re.search(text):
                        hits.append(str(p.relative_to(REPO_ROOT)))
        self.assertEqual(hits, [], f"Emojis found in: {hits}")


if __name__ == "__main__":
    unittest.main()
