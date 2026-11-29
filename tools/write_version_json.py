#!/usr/bin/env python3
"""Write public/version.json - the file the Android app polls for updates.

Why this exists
---------------
The app's update check compares versionCode from this file against its own
BuildConfig.VERSION_CODE and only announces an update when the remote number is
higher. The file used to be edited by hand, so it froze at versionCode 37 /
"1.0.0" while CI kept shipping newer builds. Result: the app never once said
"update found", and its apkUrl pointed at a stale binary, so even a forced
update would have installed an OLDER build (Android refuses that as a
downgrade).

CI now calls this on every main build with a monotonically increasing
versionCode, so the update path is real:

    python tools/write_version_json.py \
        --apk public/BlindSight-testing.apk \
        --version-code 143 --version-name 1.5.43 \
        --notes "Fix the update pipeline" --out public/version.json

The apkUrl is deliberately the version-neutral /BlindSight.apk, which Vercel
rewrites to whatever build CI published last. Nothing in the repo has to be
renamed per release, and no link can ever point at an old build again.

The sourceHash rule - read this before writing the file by hand
---------------------------------------------------------------
CI skips publishing when the sha256 of app/** already equals the `sourceHash`
stored here; that keeps a 23 MB APK out of git history on documentation-only
changes. The hash must therefore only ever be written by CI, immediately after it
has copied a real build into public/BlindSight-testing.apk. A hand-written file
carrying the hash of the current tree tells the next main build "this is already
published" when it is not, and the site keeps serving the previous APK while
version.json advertises the new one. When writing this file by hand, pass
--source-hash "" (the default) and let the next main build fill it in.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import UTC, datetime
from pathlib import Path

# The site's own download URL. Relative paths would break the Android client,
# which needs an absolute https URL to fetch.
DEFAULT_APK_URL = "https://blindsightai.vercel.app/BlindSight.apk"


def sha256_of(path: Path) -> str:
    """Checksum the APK in 1 MB chunks; a 23 MB file is read once."""
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def normalise_fingerprint(raw: str) -> str:
    """Return a SHA-256 certificate fingerprint as 64 uppercase hex, colon-separated.

    Anything else becomes an empty string, which callers publish as "unknown" -
    never as a value the app would compare against its own certificate. A wrong
    fingerprint is worse than a missing one: it makes the updater refuse a build
    that would have installed.
    """
    compact = re.sub(r"[^0-9a-fA-F]", "", raw or "")
    if len(compact) != 64:
        return ""
    return ":".join(compact[i:i + 2].upper() for i in range(0, 64, 2))


def build_payload(
    version_code: int,
    version_name: str,
    notes: str,
    apk_bytes: int,
    apk_url: str,
    commit: str,
    source_hash: str = "",
    apk_sha256: str = "",
    apk_signing_sha256: str = "",
) -> dict:
    """Assemble the version document. Kept pure so it can be tested directly."""
    return {
        "versionCode": version_code,
        "versionName": version_name,
        "apkUrl": apk_url,
        "apkBytes": apk_bytes,
        # Checksum of exactly this APK. The Android updater recomputes it after
        # downloading and refuses to install a file that does not match, so a
        # truncated download or a cache serving an older build is rejected
        # instead of handed to the package installer.
        "apkSha256": apk_sha256,
        # SHA-256 fingerprint of the certificate this APK is signed with, in
        # keytool's colon-separated form. The Android updater compares it with
        # its own certificate BEFORE downloading, so a build signed with a
        # different key is refused in a sentence instead of after a 23 MB
        # transfer. Absent when the fingerprint could not be read, which leaves
        # the older post-download check in charge - never a wrong value.
        # Validated here as well as on the command line, so no caller can publish
        # a fingerprint the app would mis-read.
        **({"apkSigningSha256": fp} if (fp := normalise_fingerprint(apk_signing_sha256)) else {}),
        "releaseNotes": notes,
        "builtAt": datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "commit": commit,
        # Hash of the app/ sources this APK was built from. CI compares it
        # against the published one so a docs-only or web-only merge does not
        # add another 23 MB binary to git history.
        "sourceHash": source_hash,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, help="path to the built APK")
    parser.add_argument("--version-code", required=True, type=int)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--notes", default="Bug fixes and reliability improvements.")
    parser.add_argument("--out", default="public/version.json")
    parser.add_argument("--apk-url", default=DEFAULT_APK_URL)
    parser.add_argument("--commit", default="")
    parser.add_argument("--source-hash", default="")
    parser.add_argument(
        "--signing-sha256",
        default="",
        help="certificate fingerprint from keytool -printcert -jarfile; empty omits it",
    )
    args = parser.parse_args(argv)

    apk = Path(args.apk)
    if not apk.is_file():
        print(f"ERROR: APK not found at {apk}", file=sys.stderr)
        return 1

    size = apk.stat().st_size
    # A debug APK is around 23 MB. Anything this small means the build produced
    # a stub, and publishing it would hand users a broken app.
    if size < 1_000_000:
        print(f"ERROR: {apk} is only {size} bytes; refusing to publish", file=sys.stderr)
        return 1

    if args.version_code <= 0:
        print("ERROR: versionCode must be positive", file=sys.stderr)
        return 1

    # A malformed fingerprint is worse than none: the app compares it against its
    # own certificate and would refuse a perfectly installable update. Anything
    # that is not 64 hex digits (colons optional, as keytool prints them) is
    # rejected here rather than published.
    signing = normalise_fingerprint(args.signing_sha256)
    if args.signing_sha256.strip() and not signing:
        print(
            f"ERROR: --signing-sha256 is not a SHA-256 fingerprint: {args.signing_sha256[:40]!r}",
            file=sys.stderr,
        )
        return 1

    payload = build_payload(
        version_code=args.version_code,
        version_name=args.version_name,
        notes=args.notes.strip()[:300] or "Bug fixes and reliability improvements.",
        apk_bytes=size,
        apk_url=args.apk_url,
        apk_sha256=sha256_of(apk),
        commit=args.commit,
        source_hash=args.source_hash,
        apk_signing_sha256=signing,
    )

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n")
    print(
        f"wrote {out}: versionCode={payload['versionCode']} "
        f"versionName={payload['versionName']} apk={size} bytes"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
