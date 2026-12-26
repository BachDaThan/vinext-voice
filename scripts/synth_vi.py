#!/usr/bin/env python3
"""Vietnamese TTS via the Non-Autoregressive pair (ViZipVoice / Piper-Vi).

Flow: registry lookup -> text normalization (scripts/vi_text.py) -> sentence
chunking -> engine -> join with 0.30 s silence -> audio QC -> WAV.

Engines
-------
vizipvoice : ViZipVoice, flow-matching NAR, 24 kHz, 30 presets + 3–8 s clone.
piper-vi   : Piper VITS, 22.05 kHz, one pass, ~100 ms/sentence.

The retired ``vieneu-turbo``/``vieneu-nano`` engine ids are still accepted as
aliases (``--engine turbo|nano``) so old scripts keep working.

Examples
--------
    python scripts/synth_vi.py --list-voices
    python scripts/synth_vi.py --text "Xin chào Việt Nam!" --out outputs/hello.wav
    python scripts/synth_vi.py --file book.txt --voice "Ngọc Linh"
    python scripts/synth_vi.py --text "Chào bạn." --engine piper-vi
    python scripts/synth_vi.py --text "Chào bạn." --clone refs/me.wav \\
        --clone-text "Đây là giọng của tôi."
    # legacy ids still resolve:
    python scripts/synth_vi.py --text "Chào." --voice "vieneu-turbo:Trúc Ly"
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path
from typing import List, Optional

import numpy as np

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts.audio_qc import render_with_qc  # noqa: E402
from scripts.tts_engines import (  # noqa: E402
    EngineUnavailable,
    find_voice,
    load_registry,
    open_piper,
    open_vizipvoice,
    preset_for,
)
from scripts.vi_text import chunk_text, find_pitfalls, prepare_text  # noqa: E402

SILENCE_SECONDS = 0.30
ENGINES = ("vizipvoice", "piper-vi")
ALIASES = {"turbo": "vizipvoice", "nano": "piper-vi"}


def read_text(args: argparse.Namespace) -> str:
    if args.text is not None:
        return args.text
    if args.file is not None:
        return Path(args.file).read_text(encoding="utf-8")
    raise SystemExit("error: provide --text or --file")


def join_pieces(pieces: List[np.ndarray], sr: int, pause: float = SILENCE_SECONDS) -> np.ndarray:
    if not pieces:
        return np.zeros(0, dtype=np.float32)
    gap = np.zeros(int(round(pause * sr)), dtype=np.float32)
    out: List[np.ndarray] = []
    for i, piece in enumerate(pieces):
        if i:
            out.append(gap)
        out.append(np.asarray(piece, dtype=np.float32).reshape(-1))
    return np.concatenate(out)


def synthesize_chunks(text: str, engine_id: str, voice: Optional[str],
                      limit: int, steps: int, speed: float,
                      clone_wav: Optional[Path] = None,
                      clone_text: Optional[str] = None):
    """Return (pcm float32, sample_rate, resolved voice label)."""
    registry = load_registry()
    cleaned, speakable = prepare_text(text)
    if not speakable:
        raise SystemExit("error: nothing speakable after normalization")
    chunks = [c for c in chunk_text(cleaned, limit) if c.strip()]
    if not chunks:
        raise SystemExit("error: nothing speakable after normalization")

    if engine_id == "piper-vi":
        piper = open_piper()
        pieces = [piper.synthesize(c, speed=speed) for c in chunks]
        return join_pieces(pieces, piper.sample_rate), piper.sample_rate, "vais1000"

    vox = open_vizipvoice(steps=steps)
    entry = find_voice(registry, voice, "vizipvoice")
    prompt = preset_for(vox, entry, clone_wav, clone_text)
    pieces = [vox.synthesize(c, prompt, speed=speed) for c in chunks]
    return join_pieces(pieces, 24000), 24000, f"{entry['name']} ({prompt.name})"


def synthesize(text: str, engine: str = "vizipvoice", voice: Optional[str] = None,
               out: Path = Path("outputs/vi.wav"), limit: int = 240,
               steps: int = 8, speed: float = 1.0,
               clone_wav: Optional[Path] = None,
               clone_text: Optional[str] = None) -> bytes:
    """Render [text] to [out] and return the WAV bytes (used by smoke tests)."""
    engine_id = ALIASES.get(engine, engine)
    if engine_id not in ENGINES:
        raise SystemExit(f"error: engine must be one of {ENGINES} (or turbo/nano)")
    started = time.time()
    joined, sr, label = synthesize_chunks(text, engine_id, voice, limit, steps, speed,
                                          clone_wav, clone_text)

    # The QC pass heals clicks/clipping instead of shipping a broken file.
    healed, report = render_with_qc(lambda: np.asarray(joined, dtype=np.float64),
                                    sr, expected_chars=len(text))
    if not report.ok:
        print(f"WARNING audio QC: {report}", file=sys.stderr)
    elif report.metrics.get("attempts", 1) > 1:
        print(f"  audio QC self-heal: {report}")
    from scripts.vizipvoice_engine import write_wav

    out = Path(out)
    write_wav(out, np.asarray(healed, dtype=np.float32), sr)
    print(f"wrote {out}  [{engine_id}, voice={label!r}, "
          f"{len(healed) / sr:.1f} s audio, {time.time() - started:.1f} s compute]")
    return out.read_bytes()


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Vietnamese TTS (ViZipVoice / Piper-Vi)")
    src = parser.add_mutually_exclusive_group(required=False)
    src.add_argument("--text", help="text to synthesize")
    src.add_argument("--file", help="UTF-8 text file to synthesize")
    parser.add_argument("--voice", default=None,
                        help="registry id, voice key, display name, or legacy alias")
    parser.add_argument("--engine", default="vizipvoice",
                        choices=[*ENGINES, *ALIASES],
                        help="vizipvoice = quality+clone (default); piper-vi = fastest")
    parser.add_argument("--steps", type=int, default=8,
                        help="flow-matching steps for vizipvoice (4 = fastest, 8 = default)")
    parser.add_argument("--speed", type=float, default=1.0, help="speaking rate (1.0 = normal)")
    parser.add_argument("--limit", type=int, default=240, help="max chars per engine call")
    parser.add_argument("--clone", default=None, help="3-8 s reference clip to clone")
    parser.add_argument("--clone-text", default=None,
                        help="transcript of the clone clip (defaults to the .txt sidecar)")
    parser.add_argument("--out", default="outputs/vi.wav", help="output WAV path")
    parser.add_argument("--list-voices", action="store_true",
                        help="list Vietnamese voices from the registry and exit")
    args = parser.parse_args(argv)

    engine_id = ALIASES.get(args.engine, args.engine)
    if args.list_voices:
        registry = load_registry()
        for entry in registry["voices"]:
            if entry["engine"] != engine_id:
                continue
            extra = " ".join(f"{k}={entry[k]}" for k in ("region", "style", "gender")
                             if entry.get(k))
            feat = f" featured={entry['featured']}" if entry.get("featured") else ""
            print(f"{entry['id']:30s} {extra:38s} clone=yes{feat}")
        if engine_id == "piper-vi":
            print("piper-vi has one MIT voice (vais1000) used as the fast path "
                  "for every Vietnamese voice.")
        return 0

    text = read_text(args)
    for warning in find_pitfalls(text):
        print(f"warning: {warning}", file=sys.stderr)
    try:
        synthesize(text, engine_id, args.voice, Path(args.out), args.limit,
                   args.steps, args.speed,
                   Path(args.clone) if args.clone else None, args.clone_text)
    except EngineUnavailable as exc:
        raise SystemExit(f"error: {exc}") from exc
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
