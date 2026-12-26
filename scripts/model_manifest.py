#!/usr/bin/env python3
"""Refuse to download a weight file whose size/hash is not pinned.

`voices/model_manifest.json` is the single catalogue: EnginePins.kt, the
Android ModelStore guard and every Python script read the same numbers. This
module is the Python reader — small on purpose, because three callers
(download_models.py, fetch_model_manifest.py, tests) need it.

A file entry looks like::

    {"path": "text_encoder.int8.onnx", "role": "text_encoder",
     "size": 5317497, "sha256": null, "size_source": ..., "sha_source": ...}

`sha256: null` means "not confirmed against the publisher yet". Those entries
are download-blocked unless the caller passes `allow_unverified=True`, because
a guessed hash makes the app reject a perfectly good download (fail-closed is
right, but only against real tampering, not against our own typo).
"""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
from typing import Dict, Iterator, List, Optional

REPO = Path(__file__).resolve().parents[1]
MANIFEST_PATH = REPO / "voices" / "model_manifest.json"
SCHEMA = "vinext-voice.models/1"

#: Engines the app offers, in control-panel order (smallest first).
ENGINES = ("piper-vi", "vizipvoice", "kokoro")

#: Licenses LICENSES.md audits; anything else is refused here too.
ALLOWED_LICENSES = ("Apache-2.0", "MIT", "CC-BY-4.0")


class ManifestError(RuntimeError):
    """The manifest is missing, malformed, or contradicts itself."""


def load(path: Path = MANIFEST_PATH) -> Dict:
    if not path.is_file():
        raise ManifestError(f"missing {path} (run scripts/fetch_model_manifest.py)")
    doc = json.loads(path.read_text(encoding="utf-8"))
    if doc.get("schema") != SCHEMA:
        raise ManifestError(f"bad schema in {path}: {doc.get('schema')!r}")
    for name, engine in doc.get("engines", {}).items():
        if engine.get("license") not in ALLOWED_LICENSES:
            raise ManifestError(f"{name}: license {engine.get('license')!r} not allowed")
        if not isinstance(engine.get("sample_rate"), int) or engine["sample_rate"] < 8000:
            raise ManifestError(f"{name}: bad sample_rate {engine.get('sample_rate')!r}")
    return doc


def dump(doc: Dict, path: Path = MANIFEST_PATH) -> None:
    """Deterministic write (sorted-independent: file order is preserved)."""
    path.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def engine(doc: Dict, engine_id: str) -> Dict:
    try:
        return doc["engines"][engine_id]
    except KeyError as exc:
        raise ManifestError(f"unknown engine {engine_id!r}") from exc


def files(meta: Dict) -> Iterator[Dict]:
    """Every downloadable file of an engine: weights first, then support files."""
    yield from meta.get("files", ())
    yield from meta.get("support", ())


def excluded_paths(meta: Dict) -> List[str]:
    return [e["path"] for e in meta.get("excluded", ())]


def sha256_of(path: Path, chunk: int = 1 << 20) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(chunk), b""):
            digest.update(block)
    return digest.hexdigest()


def check_file(path: Path, entry: Dict, allow_unverified: bool = False) -> List[str]:
    """Return the list of problems with [path] against [entry] (empty = good)."""
    problems: List[str] = []
    if not path.is_file():
        return [f"{path.name}: missing"]
    size = entry.get("size")
    if size is not None and path.stat().st_size != size:
        problems.append(f"{path.name}: {path.stat().st_size} B, manifest says {size} B")
    want = entry.get("sha256")
    if want is None:
        if allow_unverified:
            return problems
        problems.append(f"{path.name}: sha256 not pinned yet (see voices/model_manifest.json)")
        return problems
    got = sha256_of(path)
    if got != want:
        problems.append(f"{path.name}: sha256 {got[:12]}… != {want[:12]}…")
    return problems


def unresolvable_paths(engine_id: str, doc: Optional[Dict] = None) -> List[str]:
    """Files whose repo has no self-describing URL (voices/ dirs, supports)."""
    doc = doc or load()
    meta = engine(doc, engine_id)
    out = []
    for entry in files(meta):
        if entry.get("repo") == "k2-fsa/sherpa-onnx" or entry.get("url"):
            continue
        out.append(f"{meta['repo']}@{meta['revision']}/{entry['path']}")
    return out


def main(argv=None) -> int:  # pragma: no cover - inspection helper
    import sys

    doc = load()
    for name in ENGINES:
        meta = engine(doc, name)
        pinned = sum(1 for f in files(meta) if f.get("sha256"))
        total = sum(1 for _ in files(meta))
        print(f"{name:12s} {meta['license']:11s} {meta['sample_rate']:6d} Hz  "
              f"{pinned}/{total} hashes pinned  repo={meta['repo']}")
    print(f"verified_at: {doc.get('verified_at')}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
