#!/usr/bin/env python3
"""Verify an APK can actually replace the version a phone has installed.

Android refuses an update when the signing certificate changes or when the
APK is not the file version.json advertised. Both failures otherwise reach the
user as a generic "App not installed" screen after a multi-megabyte download.

Usage:
    python tools/check_apk_update.py app-debug.apk --version-json public/version.json
    python tools/check_apk_update.py installed.apk candidate.apk --same-signer

The parser reads APK Signature Scheme v2/v3 blocks directly, so this needs no
Android SDK, apksigner, Java, or network access.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import struct
import sys
from pathlib import Path

APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
SIGNATURE_BLOCK_IDS = {
    0x7109871A: "v2",
    0xF05368C0: "v3",
    0x1B93AD61: "v3.1",
}


def _u32(data: bytes, offset: int) -> tuple[int, int]:
    return struct.unpack_from("<I", data, offset)[0], offset + 4


def _length_prefixed(data: bytes, offset: int) -> tuple[bytes, int]:
    size, offset = _u32(data, offset)
    return data[offset:offset + size], offset + size


def signing_certificates(path: Path) -> list[tuple[str, bytes]]:
    """Return (scheme, DER certificate) for every v2/v3 signer in an APK."""
    data = path.read_bytes()
    eocd = data.rfind(b"PK\x05\x06")
    if eocd < 0:
        raise ValueError("not a ZIP/APK file (no end-of-central-directory record)")
    central_dir = struct.unpack_from("<I", data, eocd + 16)[0]
    footer = central_dir - 24
    if footer < 0 or data[footer + 8:footer + 24] != APK_SIG_BLOCK_MAGIC:
        raise ValueError("no APK Signature Scheme v2/v3 block")
    block_size = struct.unpack_from("<Q", data, footer)[0]
    block_start = central_dir - block_size - 8
    if block_start < 0:
        raise ValueError("invalid APK signing block size")

    pairs = data[block_start + 8:footer]
    position = 0
    certificates: list[tuple[str, bytes]] = []
    while position < len(pairs):
        pair_size = struct.unpack_from("<Q", pairs, position)[0]
        position += 8
        identifier = struct.unpack_from("<I", pairs, position)[0]
        position += 4
        value = pairs[position:position + pair_size - 4]
        position += pair_size - 4
        scheme = SIGNATURE_BLOCK_IDS.get(identifier)
        if scheme is None:
            continue
        signers, _ = _length_prefixed(value, 0)
        signer_position = 0
        while signer_position < len(signers):
            signer, signer_position = _length_prefixed(signers, signer_position)
            signed_data, _ = _length_prefixed(signer, 0)
            _, after_digests = _length_prefixed(signed_data, 0)
            certificate_sequence, _ = _length_prefixed(signed_data, after_digests)
            cert_position = 0
            while cert_position < len(certificate_sequence):
                certificate, cert_position = _length_prefixed(
                    certificate_sequence, cert_position)
                if certificate:
                    certificates.append((scheme, certificate))
    if not certificates:
        raise ValueError("APK signing block contains no signer certificate")
    return certificates


def normalise_fingerprint(value: str) -> str:
    compact = re.sub(r"[^0-9a-fA-F]", "", value or "").lower()
    return compact if len(compact) == 64 else ""


def certificate_fingerprints(path: Path) -> set[str]:
    return {
        hashlib.sha256(certificate).hexdigest()
        for _, certificate in signing_certificates(path)
    }


def check_version_metadata(apk: Path, version_path: Path) -> list[str]:
    """Return human-readable failures; an empty list means install-compatible."""
    errors: list[str] = []
    version = json.loads(version_path.read_text())
    actual_bytes = apk.stat().st_size
    actual_hash = hashlib.sha256(apk.read_bytes()).hexdigest()
    expected_bytes = int(version.get("apkBytes", 0) or 0)
    expected_hash = str(version.get("apkSha256", "")).strip().lower()
    expected_signer = normalise_fingerprint(version.get("apkSigningSha256", ""))

    if expected_bytes and actual_bytes != expected_bytes:
        errors.append(f"size is {actual_bytes}, version.json says {expected_bytes}")
    if expected_hash and actual_hash != expected_hash:
        errors.append("SHA-256 does not match version.json")
    fingerprints = certificate_fingerprints(apk)
    if expected_signer and expected_signer not in fingerprints:
        errors.append("signing certificate does not match version.json")
    if not expected_signer:
        errors.append("version.json has no usable apkSigningSha256 fingerprint")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apks", nargs="+", type=Path)
    parser.add_argument("--version-json", type=Path)
    parser.add_argument("--same-signer", action="store_true")
    args = parser.parse_args()

    try:
        if args.same_signer:
            if len(args.apks) != 2:
                parser.error("--same-signer needs exactly two APKs")
            old, new = (certificate_fingerprints(path) for path in args.apks)
            shared = old & new
            if not shared:
                print("FAIL: the APKs have different signing certificates; "
                      "Android will reject the in-place update.")
                return 1
            print("OK: both APKs share a signing certificate; "
                  "Android accepts the signature for an in-place update.")
            return 0

        if len(args.apks) != 1:
            parser.error("metadata verification needs exactly one APK")
        apk = args.apks[0]
        fingerprints = certificate_fingerprints(apk)
        print(f"APK: {apk}")
        print(f"  bytes: {apk.stat().st_size}")
        print(f"  sha256: {hashlib.sha256(apk.read_bytes()).hexdigest()}")
        for fingerprint in sorted(fingerprints):
            print("  signer: " + ":".join(
                fingerprint[i:i + 2].upper() for i in range(0, 64, 2)))
        if args.version_json:
            errors = check_version_metadata(apk, args.version_json)
            if errors:
                for error in errors:
                    print(f"FAIL: {error}")
                return 1
            print("OK: APK size, checksum and signer all match version.json")
        return 0
    except (OSError, ValueError, KeyError, struct.error, json.JSONDecodeError) as exc:
        print(f"FAIL: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
