#!/usr/bin/env python3
"""Synthesize Vietnamese speech with VieNeu (real SDK API, offline after download).

Flow: registry lookup -> text normalization + sentence-aware chunking
(scripts/vi_text.py, ~240 chars/call limit) -> vieneu.Vieneu.infer() per chunk
-> join with 0.30 s silence -> save WAV.

Examples
--------
    python scripts/synth_vi.py --list-voices
    python scripts/synth_vi.py --text "Xin chào Việt Nam!" --out outputs/hello.wav
    python scripts/synth_vi.py --file book.txt --voice "Ngọc Linh" --engine nano
    # voice may be a registry id or a bare engine voice name:
    python scripts/synth_vi.py --text "Chào bạn." --voice "vieneu-turbo:Trúc Ly"
"""

from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts.vi_text import (  # noqa: E402
    chunk_text,
    expand_pronunciation,
    prepare_text,
)
from scripts.audio_qc import render_with_qc  # noqa: E402

REGISTRY_PATH = REPO / "voices" / "registry.json"
SILENCE_SECONDS = 0.30


def load_registry() -> Dict[str, Any]:
    with open(REGISTRY_PATH, encoding="utf-8") as fh:
        return json.load(fh)


def resolve_voice(registry: Dict[str, Any], engine_key: str, voice_arg: Optional[str]):
    """Return (engine_registry_key, voice_name, sample_rate).

    ``voice_arg`` may be a registry id ('vieneu-turbo:Trúc Ly'), a bare name
    that exists in the registry for this engine, or None (engine default).
    A name unknown to the registry is passed through unchanged — the engine's
    own validation is the final authority and errors loudly.
    """
    engine_meta = registry["engines"][engine_key]
    sr = int(engine_meta["sample_rate"])
    if voice_arg is None:
        return engine_key, engine_meta["default_voice"], sr
    if ":" in voice_arg:
        for entry in registry["voices"]:
            if entry["id"] == voice_arg:
                if entry["engine"] != engine_key:
                    raise SystemExit(
                        f"error: voice {voice_arg!r} belongs to engine "
                        f"{entry['engine']!r}, not {engine_key!r}"
                    )
                return engine_key, entry["voice"], sr
        raise SystemExit(
            f"error: unknown voice id {voice_arg!r} (see --list-voices)"
        )
    # Bare name: must belong to this engine if present in the registry.
    for entry in registry["voices"]:
        if entry["engine"] == engine_key and entry["voice"] == voice_arg:
            return engine_key, entry["voice"], sr
    return engine_key, voice_arg, sr


def read_text(args: argparse.Namespace) -> str:
    if args.text is not None:
        return args.text
    if args.file is not None:
        return Path(args.file).read_text(encoding="utf-8")
    raise SystemExit("error: provide --text or --file (or use --list-voices)")


def synthesize(text: str, voice: str, mode: str, out_path: Path, limit: int) -> None:
    # Emoji/kaomoji pre-pass (disaster 1): map expressive emoji to acting
    # tags, strip decoration; an emoji-only passage skips SAFELY here --
    # before the heavy vientue import -- with no model call and no file.
    text, speakable = prepare_text(text)
    if not speakable:
        print(
            "skip: nothing speakable after emoji/kaomoji filter "
            "-- no model call, no audio written",
            file=sys.stderr,
        )
        return

    import numpy as np

    from vieneu import Vieneu  # lazy: heavy import, only needed when synthesizing

    text = expand_pronunciation(text)  # HP -> "hát pê" ... before G2P
    chunks = chunk_text(text, limit=limit)
    if not chunks:
        raise SystemExit("error: empty text after normalization")

    engine = Vieneu(mode=mode)
    try:
        sample_rate = 48000 if mode == "v3turbo" else 24000
        silence = np.zeros(int(SILENCE_SECONDS * sample_rate), dtype=np.float32)
        pieces: List[Any] = []
        started = time.time()
        for i, chunk in enumerate(chunks):
            audio = np.asarray(engine.infer(text=chunk, voice=voice))
            pieces.append(audio)
            if i < len(chunks) - 1:
                pieces.append(silence)
            print(f"  chunk {i + 1}/{len(chunks)} ({len(chunk)} chars) ok")
        joined = np.concatenate(pieces)
        # Audio QC: clip self-heal (one -1 dBFS retry), then warn loudly on
        # remaining defects instead of shipping a broken file silently.
        import sys as _sys
        _qc_in = np.asarray(joined, dtype=np.float64)
        _healed, _rep = render_with_qc(
            lambda: _qc_in, sample_rate, expected_chars=len(text),
        )
        if not _rep.ok:
            print(f"WARNING audio QC: {_rep}", file=_sys.stderr)
        elif _rep.metrics.get("attempts", 1) > 1:
            print(f"  audio QC self-heal: {_rep}")
        joined = np.asarray(_healed, dtype=joined.dtype)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        engine.save(joined, str(out_path))
        elapsed = time.time() - started
        print(
            f"wrote {out_path}  [{mode}, voice={voice!r}, "
            f"{len(joined) / sample_rate:.1f} s audio, {elapsed:.1f} s compute]"
        )
    finally:
        engine.close()


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Vietnamese TTS via VieNeu")
    src = parser.add_mutually_exclusive_group(required=False)
    src.add_argument("--text", help="text to synthesize")
    src.add_argument("--file", help="UTF-8 text file to synthesize")
    parser.add_argument("--voice", default=None,
                        help="registry id or engine voice name (default: engine default)")
    parser.add_argument("--engine", choices=["turbo", "nano"], default="turbo",
                        help="turbo = 48 kHz quality (default); nano = 24 kHz weak-CPU")
    parser.add_argument("--limit", type=int, default=240,
                        help="max chars per engine call (default 240, VieNeu ~250 limit)")
    parser.add_argument("--out", default="outputs/vi.wav", help="output WAV path")
    parser.add_argument("--list-voices", action="store_true",
                        help="list Vietnamese voices from the registry and exit")
    args = parser.parse_args(argv)

    registry = load_registry()
    engine_key = "vieneu-turbo" if args.engine == "turbo" else "vieneu-nano"

    if args.list_voices:
        for entry in registry["voices"]:
            if entry["engine"] == engine_key:
                extra = " ".join(
                    f"{k}={entry[k]}"
                    for k in ("region", "style", "gender")
                    if entry.get(k)
                )
                feat = f" featured={entry['featured']}" if entry.get("featured") else ""
                print(f"{entry['id']:34s} {extra:36s}{feat}")
        return 0

    _, voice_name, _ = resolve_voice(registry, engine_key, args.voice)
    text = read_text(args)
    print(f"engine={engine_key} voice={voice_name!r}")
    synthesize(text, voice_name, f"v3{args.engine}", Path(args.out), args.limit)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
