#!/usr/bin/env python3
"""Writes flick-phone.json for a GitHub release (docs/design/phone-updates.md §2).

Usage: release-manifest.py <apk output dir> <commit sha> <signer sha256> <out file>

The APK output dir is AGP's, holding the APK and output-metadata.json. Prints the
versionCode on stdout. Exits non-zero, writing nothing, if any field breaks the contract.
The signer is the SHA-256 of the one signing certificate, as apksigner verified it.
"""
import hashlib
import json
import os
import re
import sys

MAX_APK_BYTES = 64 * 1024 * 1024


def fail(message):
    print(f"release-manifest: {message}", file=sys.stderr)
    sys.exit(1)


def main(argv):
    if len(argv) != 5:
        fail("usage: release-manifest.py <apk output dir> <commit sha> <signer sha256> <out file>")
    apk_dir, commit, signer, out = argv[1], argv[2], argv[3], argv[4]
    with open(os.path.join(apk_dir, "output-metadata.json"), encoding="utf-8") as f:
        metadata = json.load(f)
    elements = metadata.get("elements") or []
    if len(elements) != 1:
        fail(f"expected one APK in output-metadata.json, found {len(elements)}")
    element = elements[0]
    code = element.get("versionCode")
    name = element.get("versionName")
    if not isinstance(code, int) or isinstance(code, bool) or not 1 <= code <= 2**31 - 1:
        fail("versionCode is not a positive int")
    if name != f"1.0.{code}":
        fail("versionName is not 1.0.<versionCode>")
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        fail("commit is not 40 lowercase hex characters")
    if not re.fullmatch(r"[0-9a-f]{64}", signer):
        fail("signer is not 64 lowercase hex characters")
    apk = os.path.join(apk_dir, element["outputFile"])
    size = os.path.getsize(apk)
    if not 1 <= size <= MAX_APK_BYTES:
        fail(f"APK size {size} is outside 1..{MAX_APK_BYTES}")
    digest = hashlib.sha256()
    with open(apk, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    manifest = {
        "schema": 1,
        "versionCode": code,
        "versionName": name,
        "commit": commit,
        "apk": "flick-phone.apk",
        "size": size,
        "sha256": digest.hexdigest(),
        "signer": signer,
    }
    text = json.dumps(manifest, separators=(",", ":"))
    if len(text.encode("utf-8")) > 4096:
        fail("manifest exceeds 4 KiB")
    with open(out, "w", encoding="utf-8") as f:
        f.write(text)
    print(code)


if __name__ == "__main__":
    main(sys.argv)
