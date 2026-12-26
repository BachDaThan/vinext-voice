#!/usr/bin/env python3
"""Write ``voices/ota_manifest.json`` — the Data-Only OTA index.

The Android updater (``OtaContentUpdater.kt``) fetches this file from
``raw.githubusercontent.com/BachDaThan/vinext-voice/main/voices/ota_manifest.json``
and installs **only** what it lists: the voice registry, the 14 pack JSONs and,
optionally, one signed Vietnamese-dictionary delta. Nothing else is ever
downloadable, and every entry carries the size and SHA-256 that the phone
re-checks before the atomic swap.

Because this script runs in the same repository as the data, the sizes and
hashes here are *real* (unlike a model weight, which lives on the Hub): the
manifest is verified by ``tests/test_ota_manifest.py`` and by the JVM test
``OtaContentUpdaterTest`` on every run.

Usage:
    python3 scripts/gen_ota_manifest.py              # write the file
    python3 scripts/gen_ota_manifest.py --check      # verify it is current
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
OUT = REPO / "voices" / "ota_manifest.json"

SCHEMA = "vinext-voice.ota/1"

#: Registered payloads, in the order the app installs them. ``kind`` mirrors
#: ``OtaManifest.Kind`` on the Android side.
REGISTRY = "voices/registry.json"
PACK_DIR = REPO / "voices" / "packs"

#: A dictionary delta is only listed when its signature exists *and* was
#: produced by the device key. Until then the key stays absent, which is a
#: deliberate "not offered yet" rather than a guessed hash.
DICTIONARY = REPO / "voices" / "dictionary.vndelta"
DICTIONARY_CERT = REPO / "voices" / "dictionary.vndelta.cert"
DICTIONARY_KEY = REPO / "voices" / "dictionary.vndelta.pub"

BANNED_SUFFIXES = (".so", ".dex", ".apk", ".jar", ".aar", ".zip", ".bin")


def entry(path: Path, kind: str, extra: dict | None = None) -> dict:
    data = path.read_bytes()
    rel = path.relative_to(REPO).as_posix()
    if path.suffix.lower() in BANNED_SUFFIXES:  # never, by construction
        raise SystemExit(f"refusing to list executable payload {rel}")
    item = {
        "path": rel,
        "kind": kind,
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }
    if extra:
        item.update(extra)
    return item


def build() -> dict:
    files = [entry(REPO / REGISTRY, "registry")]
    packs = sorted(PACK_DIR.glob("pack_*.json"))
    if not packs:
        raise SystemExit(f"no packs under {PACK_DIR}")
    files += [entry(pack, "pack") for pack in packs]
    if DICTIONARY.is_file() and DICTIONARY_CERT.is_file() and DICTIONARY_KEY.is_file():
        import base64

        files.append(entry(DICTIONARY, "dictionary", {
            "cert": base64.b64encode(DICTIONARY_CERT.read_bytes()).decode("ascii"),
            "public_key": DICTIONARY_KEY.read_text(encoding="utf-8").strip(),
        }))
    return {"schema": SCHEMA, "files": files}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true",
                        help="fail when the committed manifest is stale")
    args = parser.parse_args(argv)

    doc = build()
    text = json.dumps(doc, ensure_ascii=False, indent=2) + "\n"

    if args.check:
        if not OUT.is_file():
            print(f"MISSING {OUT.relative_to(REPO)}")
            return 1
        current = json.loads(OUT.read_text(encoding="utf-8"))
        if current != doc:
            print(f"STALE {OUT.relative_to(REPO)}: run scripts/gen_ota_manifest.py")
            return 1
        print(f"ota manifest OK: {len(doc['files'])} files")
        return 0

    OUT.write_text(text, encoding="utf-8")
    total = sum(f["bytes"] for f in doc["files"])
    print(f"wrote {OUT.relative_to(REPO)}: {len(doc['files'])} files, {total / 1024:.0f} KB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
