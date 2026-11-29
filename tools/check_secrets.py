#!/usr/bin/env python3
"""Fail the build when a real secret is committed, in any of four forms.

Why this file exists
--------------------
A live Groq API key sat in ``CompanionRepository.kt`` like this::

    return "iWYeCqnCcVy0iF9ZJbxvpdFgYF3bydGWb531KiAyGGx2Wfpf5RTn_ksg".reversed()

Reversed, that string is a valid ``gsk_`` key which this repository's own
scanner regex (``Open.Jarvis/scripts/public_release_check.py``) matches. Stored
backwards, the same regex cannot see it. The key therefore shipped inside every
APK that CI published, and the one control written to prevent exactly that
reported nothing.

So this scanner checks four renderings of every line:

  1. plain text
  2. the whole line reversed  -> catches ``"...".reversed()``
  3. every base64-looking token decoded
  4. every long hex run decoded

A secret that reaches a public Git history cannot be removed by deleting the
line, so the point of this gate is to stop the next one, not to excuse the last.

Self-test
---------
``--self-test`` proves the four detections work on a synthetic key before the
scanner is pointed at the tree. It runs as part of CI, so a scanner that has
quietly stopped detecting is itself a failure.

Exit code is 1 when anything real is found, so it can gate a workflow.
"""

from __future__ import annotations

import argparse
import base64
import binascii
import re
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent

# Vendor prefixes that identify a credential on sight. Deliberately narrow:
# a scanner that flags "password" in prose gets switched off.
SECRET_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("Groq API key", re.compile(r"\bgsk_[A-Za-z0-9_-]{20,}\b")),
    ("OpenAI-style API key", re.compile(r"\bsk-[A-Za-z0-9_-]{20,}\b")),
    ("Google API key", re.compile(r"\bAIza[0-9A-Za-z_-]{30,}\b")),
    ("Slack token", re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b")),
    ("GitHub token", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}\b")),
    ("AWS access key id", re.compile(r"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b")),
    ("Anthropic API key", re.compile(r"\bsk-ant-[A-Za-z0-9_-]{20,}\b")),
    # Google's newer key format. The classic AIza prefix above does not match it,
    # and a second hardcoded key in this repository used exactly this shape.
    ("Google API key (new format)", re.compile(r"\bAQ\.[A-Za-z0-9_-]{40,}\b")),
)

# The obfuscation this scanner exists for: a long opaque literal reversed at
# runtime. Reversing moves a recognisable prefix to the END of the stored text,
# so no prefix pattern can match the source line - the stored Gemini key ends in
# ".QA" rather than starting with "AQ.". The call itself is the reliable signal,
# and reversing a 28-character-or-longer literal has no innocent use here.
REVERSED_LITERAL_RE = re.compile(r'"([A-Za-z0-9_+/=.-]{28,})"\s*\.reversed\(\)')

# Files that define these patterns, or that test this scanner. Their contents
# are the regexes themselves and fixtures, not credentials.
ALLOWLIST = {
    "tools/check_secrets.py",
    "Open.Jarvis/scripts/public_release_check.py",
    "Open.Jarvis/open_jarvis/release/artifact_verifier.py",
}

PLACEHOLDER_HINTS = (
    "your_",
    "_here",
    "example",
    "placeholder",
    "xxxxxxxx",
    "changeme",
    "redacted",
    # Test fixtures. tools/test_edge_server.py drives the Groq proxy with a
    # stand-in key, and a scanner that reports its own test suite gets switched
    # off - which is how the real keys survived in the first place.
    "fake",
    "dummy",
    "for_test",
    "test_only",
    "not_a_real",
)

B64_TOKEN_RE = re.compile(r"\b[A-Za-z0-9+/_-]{24,}={0,2}\b")
HEX_RUN_RE = re.compile(r"\b(?:[0-9a-fA-F]{2}){16,}\b")
MAX_LINE = 4000

SYNTHETIC = "gsk_" + "SyntheticKeyForSelfTest1234567890abcdefgh"


def _looks_like_fixture(secret: str) -> bool:
    """Reject the obvious non-credentials: placeholders and repeated characters."""
    lowered = secret.lower()
    if any(hint in lowered for hint in PLACEHOLDER_HINTS):
        return True
    body = re.sub(r"^(gsk_|sk-ant-|sk-|AIza|xox[baprs]-|gh[pousr]_|AKIA|ASIA)", "", secret)
    # Open.Jarvis tests build fake keys as "gsk_" + "a" * 32.
    return len(set(body)) <= 2


def _find(text: str) -> list[tuple[str, str]]:
    hits: list[tuple[str, str]] = []
    for label, pattern in SECRET_PATTERNS:
        for match in pattern.finditer(text):
            secret = match.group(0)
            if not _looks_like_fixture(secret):
                hits.append((label, secret))
    return hits


def _decoded_candidates(line: str) -> list[str]:
    """Renderings of a line in which a hidden secret would become visible."""
    out = [line[::-1]]
    for token in B64_TOKEN_RE.findall(line):
        normalised = token.replace("-", "+").replace("_", "/")
        padded = normalised + "=" * (-len(normalised) % 4)
        try:
            raw = base64.b64decode(padded, validate=True)
        except (binascii.Error, ValueError):
            continue
        try:
            out.append(raw.decode("utf-8"))
        except UnicodeDecodeError:
            out.append(raw.decode("latin-1"))
    for run in HEX_RUN_RE.findall(line):
        try:
            out.append(bytes.fromhex(run).decode("utf-8", "ignore"))
        except ValueError:
            continue
    return out


def scan_line(line: str) -> list[tuple[str, str, str]]:
    """Return (form, label, redacted) triples for one line."""
    findings: list[tuple[str, str, str]] = []
    seen: set[tuple[str, str]] = set()

    for literal in REVERSED_LITERAL_RE.findall(line):
        decoded = literal[::-1]
        if _looks_like_fixture(decoded) or _looks_like_fixture(literal):
            continue
        key = ("reversed literal", decoded)
        if key not in seen:
            seen.add(key)
            findings.append(
                ('.reversed() on a long literal', "obfuscated credential", decoded)
            )

    for label, secret in _find(line):
        if (label, secret) not in seen:
            seen.add((label, secret))
            findings.append(("plain text", label, secret))

    for form in _decoded_candidates(line):
        for label, secret in _find(form):
            if (label, secret) in seen:
                continue
            # A reversed secret also appears reversed in the reversed line, so
            # label the form by whether the raw line already held it forwards.
            name = "reversed" if form == line[::-1] else "decoded"
            seen.add((label, secret))
            findings.append((name, label, secret))
    return findings


def redact(secret: str) -> str:
    return f"{secret[:8]}\u2026{secret[-4:]} ({len(secret)} chars)"


def tracked_files() -> list[str]:
    out = subprocess.run(
        ["git", "ls-files", "-z"],
        cwd=REPO_ROOT, capture_output=True, check=True,
    ).stdout
    return [p for p in out.decode("utf-8").split("\0") if p]


def is_text(path: Path) -> bool:
    try:
        with path.open("rb") as handle:
            chunk = handle.read(8192)
    except OSError:
        return False
    return b"\0" not in chunk


def scan_tree() -> list[str]:
    problems: list[str] = []
    for rel in tracked_files():
        if rel in ALLOWLIST:
            continue
        path = REPO_ROOT / rel
        if not path.is_file() or not is_text(path):
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        for lineno, line in enumerate(text.splitlines(), start=1):
            if len(line) > MAX_LINE:
                line = line[:MAX_LINE]
            for form, label, secret in scan_line(line):
                problems.append(f"{rel}:{lineno}: {label} in {form} \u2014 {redact(secret)}")
    return problems


def self_test() -> list[str]:
    """Prove each rendering is actually detected, on a synthetic key."""
    encoded_b64 = base64.b64encode(SYNTHETIC.encode()).decode()
    encoded_hex = SYNTHETIC.encode().hex()
    # A key whose vendor prefix ends up at the END of the stored text: no prefix
    # regex can match the source line, so only the .reversed() check catches it.
    new_format = "AQ." + "NewFormatGoogleKeySelfTest1234567890abcdefghij"
    cases = {
        "plain text": f'val key = "{SYNTHETIC}"',
        "reversed": f'val key = "{SYNTHETIC[::-1]}".reversed()',
        "base64": f'val key = String(decode("{encoded_b64}"))',
        "hex": f'static const char k[] = "{encoded_hex}";',
        "prefix-at-end": f'return "{new_format[::-1]}".reversed()',
    }
    failures: list[str] = []
    for name, line in cases.items():
        found = scan_line(line)
        if not found:
            failures.append(f"self-test: the {name} form was NOT detected")
        elif name != "prefix-at-end" and \
                SYNTHETIC not in "".join(secret for _, _, secret in found) and \
                SYNTHETIC[::-1] not in line:
            failures.append(f"self-test: the {name} form matched something unexpected")

    # A fixture must not be reported, or the scanner gets switched off.
    for benign in (
        'val order = listOf(1, 2, 3).reversed()',
        'val word = "stressed".reversed()',
        'os.environ["GROQ_API_KEY"] = "gsk_fake_key_for_test_only_0000000"',
        'GROQ_API_KEY=""""',
        '#   GROQ_API_KEY="gsk_yourRealKey"   <- your .env only',
        'val fake = "gsk_" + "a" * 32',
        "GROQ_KEY_RE = re.compile(r\"\\bgsk_[A-Za-z0-9_-]{20,}\\b\")",
    ):
        if scan_line(benign):
            failures.append(f"self-test: a placeholder was reported as real: {benign[:48]}")
    return failures


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true", help="only run the detection self-test")
    args = parser.parse_args()

    failures = self_test()
    if args.self_test:
        for line in failures:
            print(f"FAIL {line}")
        print("self-test: 5 renderings detected, placeholders ignored" if not failures else "self-test FAILED")
        return 1 if failures else 0

    problems = scan_tree()
    for line in failures:
        print(f"::error::{line}")
    for problem in problems:
        print(f"::error::committed secret \u2014 {problem}")

    total = len(failures) + len(problems)
    if total:
        print()
        print(f"{total} problem(s). A credential in Git history stays there after")
        print("the line is deleted: revoke it at the provider, then remove it.")
        print("Secrets belong in .env (untracked) or a CI secret, never in source.")
        return 1

    files = len(tracked_files())
    print(f"secret scan: {files} tracked files, 4 renderings checked, nothing found")
    return 0


if __name__ == "__main__":
    sys.exit(main())
