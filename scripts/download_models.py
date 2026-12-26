#!/usr/bin/env python3
"""Prefetch the pinned engine weights; verify sizes and SHA-256 before use.

Engines (all commercial-use clean — see LICENSES.md):

    vizipvoice : BachDaThan/ViZipVoice-ONNX-INT8  (Apache-2.0, INT8, 24 kHz)
                 + vocos_24khz.onnx               (MIT vocoder, 24 kHz)
    piper-vi   : rhasspy/piper-voices vi_VN/vais1000/medium (MIT, 22.05 kHz)
    kokoro     : onnx-community/Kokoro-82M-v1.0-ONNX       (Apache-2.0, 54 giọng)

The numbers come from `voices/model_manifest.json` (single source of truth,
shared with EnginePins.kt). A file whose SHA-256 is not pinned yet is refused
unless `--allow-unverified` is given — see scripts/fetch_model_manifest.py.

Examples
--------
    python scripts/download_models.py                     # everything
    python scripts/download_models.py --engine vizipvoice
    python scripts/download_models.py --engine all --smoke
    python scripts/download_models.py --verify             # re-hash local copies
    python scripts/download_models.py --engine piper-vi --allow-unverified
"""
from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path
from typing import Dict, List

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts import model_manifest  # noqa: E402

SMOKE_TEXT_VI = "Kiểm tra tải mẫu thành công."
SMOKE_TEXT_EN = "Voice pack smoke test."

#: Local cache root (same layout the Android ModelStore uses: one dir / engine).
CACHE = Path.home() / ".cache" / "vinext-voice" / "models"


def _target(engine_id: str, entry: Dict) -> Path:
    """Weights land flattened (basename) except piper, which keeps its tree."""
    name = entry["path"]
    if engine_id == "piper-vi":
        return CACHE / engine_id / name
    return CACHE / engine_id / Path(name).name


def _download(engine_id: str, meta: Dict, entry: Dict, allow_unverified: bool) -> List[str]:
    from huggingface_hub import hf_hub_download

    dest = _target(engine_id, entry)
    dest.parent.mkdir(parents=True, exist_ok=True)
    repo = entry.get("repo") or meta["repo"]
    if entry.get("url"):  # direct asset (vocoder)
        if not dest.is_file():
            import urllib.request

            print(f"  {entry['url']} -> {dest}")
            urllib.request.urlretrieve(entry["url"], dest)  # noqa: S310 - pinned URL
    elif entry["role"] == "voice_presets":
        # A whole directory of small preset files: snapshot_download it.
        from huggingface_hub import snapshot_download

        local = snapshot_download(repo, allow_patterns=[f"{entry['path']}/*"])
        src = Path(local) / entry["path"]
        dst = CACHE / engine_id / entry["path"]
        if dst.exists():
            shutil.rmtree(dst)
        shutil.copytree(src, dst)
        return [f"{entry['path']}/: {len(list(dst.iterdir()))} files"]
    else:
        hf_hub_download(repo_id=repo, filename=entry["path"],
                        revision=entry.get("revision") or meta.get("revision", "main"),
                        local_dir=str(dest.parent))
        if not dest.is_file():  # nested HF layouts keep the path
            nested = dest.parent / entry["path"]
            if nested.is_file():
                shutil.move(str(nested), dest)
    return model_manifest.check_file(dest, entry, allow_unverified=allow_unverified)


def fetch(engine_id: str, allow_unverified: bool = False, verify_only: bool = False) -> int:
    doc = model_manifest.load()
    meta = model_manifest.engine(doc, engine_id)
    print(f"[{engine_id}] {meta['title']} ({meta['license']}, {meta['sample_rate']} Hz)")
    problems: List[str] = []
    for entry in model_manifest.files(meta):
        dest = _target(engine_id, entry)
        if verify_only and not dest.exists():
            continue
        if not verify_only:
            problems += _download(engine_id, meta, entry, allow_unverified)
        else:
            problems += model_manifest.check_file(dest, entry, allow_unverified=allow_unverified)
        if dest.is_file():
            mb = dest.stat().st_size / 1e6
            print(f"  {dest.name}: {mb:.1f} MB")
    for p in problems:
        print(f"  ! {p}")
    return 1 if problems else 0


def delete(engine_id: str) -> None:
    target = CACHE / engine_id
    if not target.exists():
        print(f"  nothing cached for {engine_id}")
        return
    size = sum(f.stat().st_size for f in target.rglob("*") if f.is_file())
    shutil.rmtree(target)
    print(f"  {engine_id}: freed {size / 1e6:.0f} MB")


def smoke(engine_id: str) -> None:
    out_dir = REPO / "outputs"
    out_dir.mkdir(parents=True, exist_ok=True)

    if engine_id == "vizipvoice":
        from scripts.synth_vi import synthesize

        wav = synthesize(SMOKE_TEXT_VI, engine="vizipvoice", voice="adam")
        out = out_dir / "smoke_vizipvoice.wav"
        (out).write_bytes(wav)
        print(f"  vizipvoice: OK -> {out}")
    elif engine_id == "piper-vi":
        from scripts.synth_vi import synthesize

        (out_dir / "smoke_piper_vi.wav").write_bytes(
            synthesize(SMOKE_TEXT_VI, engine="piper-vi", voice="vais1000"))
        print(f"  piper-vi: OK -> {out_dir / 'smoke_piper_vi.wav'}")
    elif engine_id == "kokoro":
        import wave

        import numpy as np
        from kokoro import KPipeline

        pipeline = KPipeline(lang_code="a")
        pieces = [np.asarray(r.audio, dtype=np.float32)
                  for r in pipeline(SMOKE_TEXT_EN, voice="af_heart")
                  if r.audio is not None]
        if not pieces:
            raise SystemExit("kokoro smoke failed: no audio")
        pcm = (np.clip(np.concatenate(pieces), -1, 1) * 32767).astype("<i2")
        out = out_dir / "smoke_kokoro.wav"
        with wave.open(str(out), "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(24000)
            wf.writeframes(pcm.tobytes())
        print(f"  kokoro: OK -> {out}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--engine", choices=[*model_manifest.ENGINES, "all"], default="all")
    parser.add_argument("--delete", action="store_true",
                        help="remove the selected engine's weights instead of fetching")
    parser.add_argument("--smoke", action="store_true", help="one short synthesis per engine")
    parser.add_argument("--verify", action="store_true",
                        help="re-hash what is already on disk (no download)")
    parser.add_argument("--allow-unverified", action="store_true",
                        help="permit files whose SHA-256 is not pinned yet")
    args = parser.parse_args(argv)

    engines = list(model_manifest.ENGINES) if args.engine == "all" else [args.engine]
    if args.delete:
        for engine in engines:
            delete(engine)
        return 0
    failures = 0
    for engine in engines:
        failures += fetch(engine, allow_unverified=args.allow_unverified,
                          verify_only=args.verify)
        if args.smoke and not (args.verify or args.delete):
            print(f"[{engine}] smoke synthesis...")
            smoke(engine)
    pinned = sum(1 for e in model_manifest.load()["engines"].values()
                 for f in model_manifest.files(e) if f.get("sha256"))
    print(f"done. {pinned} file(s) have a pinned SHA-256 "
          f"(python scripts/fetch_model_manifest.py to pin more).")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
