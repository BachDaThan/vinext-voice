#!/usr/bin/env python3
"""Prefetch model weights for offline use; optionally smoke-test each engine.

Repositories fetched (all Apache-2.0 — LICENSES.md):
    turbo  : pnnbao-ump/VieNeu-TTS-v3-Turbo  (backbone graphs, voices)
             OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano  (audio codec)
    nano   : pnnbao-ump/VieNeu-TTS-v3-Nano   (self-contained ONNX)
    kokoro : hexgrad/Kokoro-82M              (model.safetensors + voices/*.pt)
    openvoice : myshell-ai/OpenVoice         (MIT tone-colour converter)

The engines themselves download on first use anyway; this script just does it
up front (and verifies the whole chain when --smoke is given).

Examples
--------
    python scripts/download_models.py                  # everything
    python scripts/download_models.py --engine turbo   # one engine
    python scripts/download_models.py --engine all --smoke
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path
from typing import Dict, List

REPO = Path(__file__).resolve().parents[1]
SMOKE_TEXT_VI = "Kiểm tra tải mẫu thành công."
SMOKE_TEXT_EN = "Voice pack smoke test."

FETCH: Dict[str, List[str]] = {
    "turbo": [
        "pnnbao-ump/VieNeu-TTS-v3-Turbo",
        "OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano",
    ],
    "nano": ["pnnbao-ump/VieNeu-TTS-v3-Nano"],
    "kokoro": ["hexgrad/Kokoro-82M"],
    # OpenVoice V2 (MIT) — tone-colour converter used by scripts/voice_convert.py
    "openvoice": ["myshell-ai/OpenVoice"],
}


def _folder_size(path: Path) -> int:
    return sum(f.stat().st_size for f in path.rglob("*") if f.is_file())


def fetch(engine: str) -> None:
    from huggingface_hub import snapshot_download

    for repo in FETCH[engine]:
        started = time.time()
        local = snapshot_download(repo)
        size_mb = _folder_size(Path(local)) / 1e6
        print(f"  {repo}: {size_mb:.0f} MB in {time.time() - started:.0f}s -> {local}")


def delete(engine: str) -> None:
    """Remove the engine's snapshots from the local HuggingFace cache.

    Frees disk for real (each repo is tens to hundreds of MB). Unknown /
    never-fetched repos are reported, not an error.
    """
    from huggingface_hub import scan_cache_dir

    repos = set(FETCH[engine])
    cache = scan_cache_dir()
    hits = [r for r in cache.repos if r.repo_id in repos]
    if not hits:
        print(f"  nothing cached for {sorted(repos)}")
        return
    for repo in hits:
        info = cache.delete_revisions(*[r.commit_hash for r in repo.revisions])
        print(f"  {repo.repo_id}: freed {info.deleted_size / 1e6:.0f} MB")


def smoke(engine: str) -> None:
    out_dir = REPO / "outputs"
    out_dir.mkdir(parents=True, exist_ok=True)

    if engine in ("turbo", "nano"):
        from vieneu import Vieneu

        mode = "v3turbo" if engine == "turbo" else "v3nano"
        tts = Vieneu(mode=mode)
        try:
            audio = tts.infer(text=SMOKE_TEXT_VI)
            out = out_dir / f"smoke_{engine}.wav"
            tts.save(audio, str(out))
            print(f"  {engine}: OK -> {out}")
        finally:
            tts.close()

    if engine == "kokoro":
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
    parser.add_argument("--engine",
                        choices=["turbo", "nano", "kokoro", "openvoice", "all"],
                        default="all")
    parser.add_argument("--delete", action="store_true",
                        help="remove the selected engine's weights from the "
                             "HF cache instead of fetching them")
    parser.add_argument("--smoke", action="store_true",
                        help="run one short synthesis per engine after fetching")
    parser.add_argument("--fetch-only", action="store_true",
                        help="alias for the default behavior (explicitness)")
    args = parser.parse_args(argv)

    engines = list(FETCH) if args.engine == "all" else [args.engine]
    if args.delete:
        for engine in engines:
            print(f"[{engine}] deleting cached weights...")
            delete(engine)
        return 0
    for engine in engines:
        print(f"[{engine}] fetching weights...")
        fetch(engine)
        if args.smoke:
            if engine == "openvoice":
                print(f"[{engine}] smoke not applicable "
                      "(converter, not a TTS engine — test via voice_convert.py)")
                continue
            print(f"[{engine}] smoke synthesis...")
            smoke(engine)
    print("done." + ("" if args.smoke else " Run with --smoke to verify end-to-end."))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
