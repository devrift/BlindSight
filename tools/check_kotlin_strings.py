#!/usr/bin/env python3
"""Fail fast on unbalanced Kotlin string literals.

Why this exists
---------------
Kotlin compiles only in the `apk` workflow, which takes about three minutes and
runs a full Gradle build. Twice, a hand-edited TalkBack string lost its closing
quote and the mistake was only caught by that slow job - after it had already been
pushed. A missing quote is a one-line, one-second check, so it now runs inside the
fast `lint-and-test` job instead.

The check is deliberately narrow: it counts quote characters per line and flags an
odd count, which is the signature of an unterminated string. It understands the
three constructs that legitimately produce an odd count:

* escaped quotes  -> ``\\"`` inside a string
* char literals   -> ``if (ch == '"') break``
* raw strings     -> ``\"\"\"...\"\"\"`` spanning several lines

Anything else with an odd count is reported with its file and line so a human can
look at exactly one line.
"""

from __future__ import annotations

import pathlib
import re
import sys

CHAR_LITERAL = re.compile(r"'(?:\\.|[^'\\])'")


def odd_quote_lines(path: pathlib.Path) -> list[tuple[int, str]]:
    """Return (line number, text) for every line with an unbalanced quote."""
    problems: list[tuple[int, str]] = []
    inside_raw_string = False

    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        stripped = line.replace('\\"', "")      # escaped quotes never close a string
        stripped = CHAR_LITERAL.sub("''", stripped)  # char literals may hold a quote

        if stripped.count('"""') % 2 == 1:
            # This line opens or closes a multi-line raw string; its own quote
            # count is meaningless, but it flips the state for the lines after it.
            inside_raw_string = not inside_raw_string
            continue
        if inside_raw_string or '"""' in stripped:
            continue

        if stripped.count('"') % 2 == 1:
            problems.append((number, line.rstrip()))

    return problems


def main(argv: list[str]) -> int:
    root = pathlib.Path(argv[1] if len(argv) > 1 else "app")
    files = sorted(root.rglob("*.kt"))
    if not files:
        print(f"no .kt files under {root}")
        return 1

    total = 0
    for path in files:
        for number, text in odd_quote_lines(path):
            total += 1
            print(f"unbalanced string literal {path}:{number}")
            print(f"    {text.strip()[:160]}")
            # Emit a GitHub Actions annotation so the failure shows on the run
            # summary even where job logs cannot be downloaded.
            print(f"::error file={path},line={number}::Unterminated Kotlin string literal")

    if total:
        print(f"\n{total} line(s) have an odd number of quote characters.")
        print("A Kotlin string must open and close on the same line unless it uses triple quotes.")
        return 1

    print(f"kotlin string check: {len(files)} files clean")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
