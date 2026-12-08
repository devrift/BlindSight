#!/usr/bin/env python3
"""Mutation-test the new web/key security gates, restoring after every case."""
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def test_python() -> str:
    """Find an interpreter that can run the suite instead of skipping it."""
    candidates = [
        os.environ.get("BLINDSIGHT_TEST_PYTHON"),
        sys.executable,
        str(ROOT / ".venv" / "bin" / "python"),
        "/tmp/fl/bin/python",
    ]
    for candidate in candidates:
        if not candidate or not Path(candidate).exists():
            continue
        probe = subprocess.run(
            [candidate, "-c", "import flask"],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if probe.returncode == 0:
            return candidate
    raise SystemExit(
        "no Python with Flask available; install edge_server/requirements.txt "
        "or set BLINDSIGHT_TEST_PYTHON"
    )


TEST = [test_python(), 'tools/test_edge_server.py']

CASES = [
    ('vite.config.ts',
     "envPrefix: ['VITE_'],",
     "envPrefix: ['VITE_', 'GEMINI_'],",
     'public GEMINI_ env prefix'),
    ('src/services/visionAi.ts',
     "import { LanguageCode } from '../types';",
     "import { LanguageCode } from '../types';\nconst LEAK = 'https://api.groq.com/openai/v1/chat/completions';",
     'direct browser provider endpoint'),
    ('api/ai.py',
     '+ ":generateContent"',
     '+ ":generateContent?key=" + key',
     'Gemini key in server URL'),
    ('api/ai.py',
     '"imageAttached": image is not None,',
     '"imageAttached": False,',
     'false image attachment claim'),
    ('edge_server/jarvis_voice.py',
     'models/{model}:generateContent"',
     'models/{model}:generateContent?key={api_key}"',
     'gateway key in URL'),
    ('app/src/main/java/com/example/data/repository/CompanionRepository.kt',
     'models/$model:generateContent"',
     'models/$model:generateContent?key=$apiKey"',
     'Android key in URL'),
    ('src/App.tsx',
     'aria-live="polite"',
     'aria-live="off"',
     'silent assistant response'),
    ('public/assets/js/main.js',
     "document.getElementById(item.href.slice(1))",
     "true",
     'broken search anchors'),
    ('vite.config.ts',
     "headers: { Origin: publicAiOrigin }",
     "headers: {}",
     'local proxy forwards a localhost Origin'),
    ('app/src/main/java/com/example/data/repository/CompanionRepository.kt',
     ('        // The normal phone path: no provider credential is stored on device.\n'
      '        transcribeWithGateway(wavBytes, lang)'),
     ('        // The normal phone path: no provider credential is stored on device.\n'
      '        SpeechTranscriptionResult()'),
     'keyless phone skips gateway transcription'),
    ('app/src/main/java/com/example/ui/BlindSightViewModel.kt',
     '            helper.pauseListening { beginDirectRecording(generation) }',
     '            beginDirectRecording(generation)',
     'AudioRecord opens before recognizer release'),
    ('app/src/main/java/com/example/service/SpeechRecognizerHelper.kt',
     '                if (bestText.isNotBlank()) {\n                    onResult(bestText)\n                }',
     ('                if (bestText.isNotBlank()) {\n                    onResult(bestText)\n                }\n'
      '                startListening(currentLanguageCode, forceRestart = true)'),
     'a completed tap restarts the microphone by itself'),
    ('app/src/main/java/com/example/service/SpeechRecognizerHelper.kt',
     '    @Volatile private var isPaused = false',
     '    @Volatile private var isPaused = false\n    var isContinuousMode = true',
     'continuous wake-word listening returns'),
    ('app/src/main/java/com/example/service/SpeechRecognizerHelper.kt',
     ('                if (error == SpeechRecognizer.ERROR_NO_MATCH ||\n'
      '                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT\n'
      '                ) {\n'
      '                    onError("I didn\'t hear anything. Tap to speak again.")\n'
      '                    return\n'
      '                }'),
     ('                if (error == SpeechRecognizer.ERROR_NO_MATCH ||\n'
      '                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT\n'
      '                ) {\n'
      '                    onError("I didn\'t hear anything. Tap to speak again.")\n'
      '                    startListening(currentLanguageCode, forceRestart = true)\n'
      '                    return\n'
      '                }'),
     'a no-match error restarts the microphone without a tap'),
    ('edge_server/jarvis_voice.py',
     ('        print("[BlindSight] Continuous wake-word listening is disabled; "\n'
      '              "microphone capture is tap/request-triggered only.", flush=True)'),
     ('        self._listener_thread = threading.Thread(target=lambda: None)\n'
      '        self._listener_thread.start()'),
     'continuous gateway microphone listener returns'),
    ('app/src/main/java/com/example/ui/BlindSightViewModel.kt',
     ('        speechRecognizerHelper?.startListening(_uiState.value.language.code, forceRestart = false)\n'
      '        armSystemCommandTimeout()'),
     '        speechRecognizerHelper?.startListening(_uiState.value.language.code, forceRestart = false)',
     'system-recognizer command listens forever'),
    ('app/src/main/java/com/example/service/SpeechRecognizerHelper.kt',
     ('            val needsReleaseWait = isListening || recognitionSessionActive ||\n'
      '                stopInProgress || awaitingFinalResult'),
     ('            val needsReleaseWait = isListening || recognitionSessionActive ||\n'
      '                stopInProgress'),
     'pause after end-of-speech opens recorder during final results'),
]


def run():
    proc = subprocess.run(TEST, check=False, cwd=ROOT, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, text=True)
    return proc.returncode, proc.stdout


baseline_code, baseline_output = run()
if baseline_code != 0 or "SKIP: flask" in baseline_output:
    print("baseline suite is not runnable; refusing to call failures mutations")
    print(baseline_output[-4000:])
    raise SystemExit(2)

failures = 0
with tempfile.TemporaryDirectory() as tmp:
    tmp = Path(tmp)
    for rel, old, new, label in CASES:
        path = ROOT / rel
        backup = tmp / (rel.replace('/', '__') + '.bak')
        shutil.copy2(path, backup)
        try:
            text = path.read_text()
            if old not in text:
                print(f'ANCHOR MISSING: {label}')
                failures += 1
                continue
            path.write_text(text.replace(old, new, 1))
            code, output = run()
            fails = [line for line in output.splitlines()
                     if line.startswith('[FAIL]')]
            if code == 0 or not fails:
                print(f'NOT CAUGHT: {label}')
                failures += 1
            else:
                print(f'caught: {label} ({len(fails)} failing check(s))')
        finally:
            shutil.copy2(backup, path)

print('mutation test:', 'FAILED' if failures else 'all mutations caught')
sys.exit(1 if failures else 0)
