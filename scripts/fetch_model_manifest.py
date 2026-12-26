#!/usr/bin/env python3
"""Fill in (or check) the real sizes and SHA-256 of `voices/model_manifest.json`.

Why a script instead of committed numbers
----------------------------------------
HuggingFace is often unreachable from build sandboxes and is always
unreachable from a phone. The repo therefore commits a *pinned* manifest and
this script reconciles it with the publisher:

    python scripts/fetch_model_manifest.py            # fill from HF, write back
    python scripts/fetch_model_manifest.py --check     # fail when drift is found
    python scripts/fetch_model_manifest.py --engine piper-vi
    python scripts/fetch_model_manifest.py --dry-run

Where the numbers come from
---------------------------
* ``manifest.json`` of the model repo (ViZipVoice publishes one with sizes and
  hashes) — fetched first, because it is the publisher's own statement.
* the Hub model-tree API ``/api/models/{repo}/tree/{rev}?recursive=1``, whose
  ``lfs.oid`` **is** the SHA-256 of a large file (and ``size`` its length).
* a plain ``sha256`` of files we can actually reach (GitHub release assets).

Nothing is ever invented: a file that cannot be resolved keeps its nulls, and
``--check`` reports it as "unresolved" instead of "drift".
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
import urllib.error
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Tuple

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from scripts import model_manifest  # noqa: E402

HF = "https://huggingface.co"
UA = {"User-Agent": "vinext-voice-manifest/1"}
TIMEOUT = 30


def _get(url: str, timeout: int = TIMEOUT) -> Optional[bytes]:
    try:
        req = urllib.request.Request(url, headers=UA)
        with urllib.request.urlopen(req, timeout=timeout) as fh:  # noqa: S310 - pinned hosts
            return fh.read()
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        print(f"  ! {url}: {exc}", file=sys.stderr)
        return None


def hub_manifest(repo: str) -> Dict[str, Dict]:
    """{path: {size, sha256}} from the repo's own manifest.json (if any)."""
    raw = _get(f"{HF}/{repo}/resolve/main/manifest.json")
    if not raw:
        return {}
    try:
        doc = json.loads(raw)
    except json.JSONDecodeError:
        print("  ! manifest.json is not JSON", file=sys.stderr)
        return {}
    out: Dict[str, Dict] = {}
    for entry in doc.get("files", doc if isinstance(doc, list) else []):
        if not isinstance(entry, dict):
            continue
        path = entry.get("path") or entry.get("name") or entry.get("file")
        if not path:
            continue
        out[path] = {
            "size": entry.get("size") or entry.get("bytes"),
            "sha256": (entry.get("sha256") or entry.get("hash") or entry.get("oid") or "").lower() or None,
        }
    return out


def hub_tree(repo: str, revision: str = "main") -> Dict[str, Dict]:
    """{path: {size, sha256}} from the model-tree API (lfs.oid == sha256)."""
    raw = _get(f"{HF}/api/models/{repo}/tree/{revision}?recursive=1")
    if not raw:
        return {}
    try:
        items = json.loads(raw)
    except json.JSONDecodeError:
        return {}
    out: Dict[str, Dict] = {}
    for item in items:
        if item.get("type") != "file":
            continue
        lfs = item.get("lfs") or {}
        oid = lfs.get("oid")
        out[item["path"]] = {
            "size": item.get("size"),
            "sha256": oid.lower() if isinstance(oid, str) and len(oid) == 64 else None,
        }
    return out


def direct_sha256(url: str) -> Optional[Tuple[int, str]]:
    """(size, sha256) of a directly reachable file (e.g. a release asset)."""
    try:
        req = urllib.request.Request(url, headers=UA)
        digest = hashlib.sha256()
        size = 0
        with urllib.request.urlopen(req, timeout=TIMEOUT) as fh:  # noqa: S310 - pinned hosts
            for block in iter(lambda: fh.read(1 << 20), b""):
                size += len(block)
                digest.update(block)
        return size, digest.hexdigest()
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        print(f"  ! {url}: {exc}", file=sys.stderr)
        return None


def resolve(doc: Dict, only: Optional[str] = None, dry_run: bool = False) -> Dict[str, List[str]]:
    """Reconcile one or all engines. Returns {engine: [report lines]}."""
    report: Dict[str, List[str]] = {}
    for name, meta in doc["engines"].items():
        if only and name != only:
            continue
        lines: List[str] = []
        repo = meta["repo"]
        own = hub_manifest(repo) if repo.startswith(("BachDaThan/", "contextboxai/")) else {}
        tree = hub_tree(repo, meta.get("revision", "main"))
        for entry in model_manifest.files(meta):
            path = entry["path"]
            source: Optional[Dict] = own.get(path) or tree.get(path)
            if source is None and entry.get("url"):
                got = direct_sha256(entry["url"])
                source = {"size": got[0], "sha256": got[1]} if got else None
            if source is None:
                lines.append(f"unresolved  {path} (publisher unreachable; keeps "
                             f"size={entry.get('size')} sha256={str(entry.get('sha256'))[:12]})")
                continue
            changed = []
            for key in ("size", "sha256"):
                new = source.get(key)
                if new and entry.get(key) != new:
                    changed.append(f"{key}: {entry.get(key)} -> {new}")
                    if not dry_run:
                        entry[key] = new
                        entry[f"{key}_source"] = f"hf:{repo}@{meta.get('revision', 'main')}" \
                            if not entry.get("url") else "github-release"
            lines.append(("updated    " if changed else "ok         ") + path +
                         ("" if not changed else "  [" + "; ".join(changed) + "]"))
        report[name] = lines
    return report


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--engine", default=None, help="only this engine id")
    parser.add_argument("--check", action="store_true",
                        help="report drift but do not write (non-zero on drift)")
    parser.add_argument("--dry-run", action="store_true", help="same as --check")
    parser.add_argument("--manifest", default=str(model_manifest.MANIFEST_PATH))
    args = parser.parse_args(argv)

    path = Path(args.manifest)
    doc = model_manifest.load(path)
    write = not (args.check or args.dry_run)
    report = resolve(doc, only=args.engine, dry_run=not write)

    drift = 0
    for engine, lines in report.items():
        print(f"[{engine}]")
        for line in lines:
            print(f"  {line}")
            drift += line.startswith("updated")
    if write:
        pinned = sum(1 for e in doc["engines"].values()
                     for f in model_manifest.files(e) if f.get("sha256"))
        if pinned:
            doc["verified_at"] = "pinned by scripts/fetch_model_manifest.py"
        model_manifest.dump(doc, path)
        print(f"wrote {path}")
    else:
        print(f"drift: {drift} file(s) differ from the manifest")
    return 1 if (not write and drift) else 0


if __name__ == "__main__":
    raise SystemExit(main())
