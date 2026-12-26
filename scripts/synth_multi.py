#!/usr/bin/env python3
"""Synthesize any registry language with the engine that actually speaks it.

Three engines sit behind one CLI, and the language picks the default:

    vi        -> vizipvoice  (ViZipVoice NAR, 24 kHz, zero-shot clone 3-8 s)
    vi        -> piper-vi    (VITS one pass, 22.05 kHz, ~100 ms/sentence)
    en/es/fr/hi/it/ja/pt/zh -> kokoro (Kokoro-82M, 24 kHz, 54 voices)

`--engine` overrides the guess. `piper-vi` has exactly one Vietnamese voice,
so it refuses other languages instead of quietly speaking gibberish.

Kokoro language codes (full tags are mapped for convenience):
    en-US/a, en-GB/b, es/e, fr/f, hi/h, it/i, pt-BR/p, ja/j, zh/z
    (ja needs: pip install 'misaki[ja]'   zh needs: pip install 'misaki[zh]')
Non-English kokoro also needs espeak-ng:  apt-get install espeak-ng

Examples
--------
    python scripts/synth_multi.py --list-voices
    python scripts/synth_multi.py --lang vi --text "Chao ban, hom nay troi dep."
    python scripts/synth_multi.py --lang en --voice af_heart --text "Hello."
    python scripts/synth_multi.py --lang vi --engine piper-vi --text "Doc nhanh."
    python scripts/synth_multi.py --lang ja --voice jf_alpha --text "こんにちは。"
    python scripts/synth_multi.py --lang en --file chapter.txt --speed 1.1 \
        --out outputs/chapter.wav
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts.tts_engines import (  # noqa: E402
    EngineUnavailable,
    find_voice,
    load_registry,
    open_kokoro,
    open_piper,
    open_vizipvoice,
    preset_for,
)
from scripts.vizipvoice_engine import write_wav  # noqa: E402

ENGINES = ("vizipvoice", "piper-vi", "kokoro")

# Full/BCP-47 tags -> KPipeline lang_code (kokoro/pipeline.py ALIASES + LANG_CODES).
LANG_TO_CODE = {
    "en": "a", "en-us": "a", "us": "a",
    "en-gb": "b", "gb": "b",
    "es": "e", "fr": "f", "hi": "h", "it": "i",
    "pt": "p", "pt-br": "p",
    "ja": "j", "zh": "z", "zh-cn": "z",
    # bare codes pass through:
    "a": "a", "b": "b", "e": "e", "f": "f", "h": "h",
    "i": "i", "p": "p", "j": "j", "z": "z",
}


def is_vietnamese(lang: str) -> bool:
    low = lang.strip().lower()
    return low in ("vi", "vi-vn", "vn") or low.startswith("vi-")


def lang_to_code(lang: str) -> str:
    code = LANG_TO_CODE.get(lang.strip().lower())
    if code is None:
        known = sorted({k for k in LANG_TO_CODE if len(k) > 1})
        raise SystemExit(f"error: unsupported lang {lang!r}; supported: {known}")
    return code


def pick_engine(lang: str, requested: str) -> str:
    """`auto` means: Vietnamese -> vizipvoice, everything else -> kokoro."""
    if requested != "auto":
        if requested not in ENGINES:
            raise SystemExit(f"error: unknown engine {requested!r}; pick {list(ENGINES)}")
        if requested in ("piper-vi", "vizipvoice") and not is_vietnamese(lang):
            raise SystemExit(
                f"error: {requested} only speaks Vietnamese, not {lang!r} "
                f"(use --engine kokoro)")
        return requested
    return "vizipvoice" if is_vietnamese(lang) else "kokoro"


def default_voice(registry: Dict[str, Any], lang: str, engine: str) -> Dict[str, Any]:
    key = "vi" if is_vietnamese(lang) else lang.lower()
    default_id = registry.get("defaults", {}).get(key)
    if default_id:
        for entry in registry["voices"]:
            if entry["id"] == default_id and entry["engine"] == engine:
                return entry
    for entry in registry["voices"]:
        if entry["engine"] != engine:
            continue
        if entry["lang"].lower().startswith(lang.strip().lower()[:2]):
            return entry
    raise SystemExit(
        f"error: no {engine} voice for lang {lang!r} in the registry "
        f"(see --list-voices)")


def read_text(args: argparse.Namespace) -> str:
    if args.text is not None:
        return args.text
    if args.file is not None:
        return Path(args.file).read_text(encoding="utf-8")
    raise SystemExit("error: provide --text or --file (or use --list-voices)")


def render(engine: str, text: str, entry: Dict[str, Any], lang_code: str,
           speed: float, steps: int, clone_wav: Optional[Path]) -> tuple:
    """-> (samples, sample_rate). One branch per engine, never mixed."""
    from scripts.vi_text import chunk_text, expand_pronunciation, prepare_text

    if engine == "piper-vi":
        pipe = open_piper()
        return pipe.synthesize(text, speed=speed), pipe.sample_rate

    if engine == "kokoro":
        import numpy as np

        pipeline = open_kokoro(lang_code)
        pieces = [np.asarray(r.audio, dtype=np.float64)
                  for r in pipeline(text, voice=entry["voice"], speed=speed,
                                    split_pattern=r"\n+")
                  if getattr(r, "audio", None) is not None]
        if not pieces:
            return np.zeros(0), 24000
        return np.concatenate(pieces), 24000

    # vizipvoice: chunk long text so the non-autoregressive pass stays cheap.
    import numpy as np

    clean, _ = prepare_text(text)
    vox = open_vizipvoice(steps=steps)
    prompt = preset_for(vox, entry, clone_wav=clone_wav)
    pieces: List[Any] = []
    for chunk in chunk_text(expand_pronunciation(clean)):
        if pieces:
            pieces.append(np.zeros(int(0.18 * vox.sample_rate)))
        pieces.append(np.asarray(vox.synthesize(chunk, prompt, speed=speed),
                                 dtype=np.float64))
    if not pieces:
        return np.zeros(0), vox.sample_rate
    return np.concatenate(pieces), vox.sample_rate


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Multilingual TTS (3 engines)")
    src = parser.add_mutually_exclusive_group(required=False)
    src.add_argument("--text", help="text to synthesize")
    src.add_argument("--file", help="UTF-8 text file to synthesize")
    parser.add_argument("--lang", help="language tag (vi, en, en-US, ja, zh, es, ...)")
    parser.add_argument("--engine", default="auto", choices=("auto",) + ENGINES,
                        help="auto = vizipvoice for vi, kokoro otherwise")
    parser.add_argument("--voice", default=None,
                        help="registry id or engine voice key (default: registry)")
    parser.add_argument("--speed", type=float, default=1.0, help="speaking rate")
    parser.add_argument("--steps", type=int, default=8,
                        help="vizipvoice flow-matching steps (4 = fast, 8 = default)")
    parser.add_argument("--clone-wav", default=None,
                        help="3-8 s clip to clone instead of the registry preset")
    parser.add_argument("--out", default="outputs/multi.wav", help="output WAV path")
    parser.add_argument("--list-voices", action="store_true",
                        help="list every registry voice and exit")
    args = parser.parse_args(argv)

    registry = load_registry()

    if args.list_voices:
        for engine in ENGINES:
            rows = [v for v in registry["voices"] if v["engine"] == engine]
            print(f"== {engine} ({len(rows)} voices) ==")
            current = None
            for entry in rows:
                if entry["lang"] != current:
                    current = entry["lang"]
                    print(f"-- {current} --")
                print(f"  {entry['voice']:20s} {entry['gender']:6s} {entry['name']}")
        return 0

    if not args.lang:
        raise SystemExit("error: --lang is required (or use --list-voices)")

    engine = pick_engine(args.lang, args.engine)
    entry = (find_voice(registry, args.voice, engine) if args.voice
             else default_voice(registry, args.lang, engine))
    text = read_text(args)

    from scripts.vi_text import prepare_text

    text, speakable = prepare_text(text)
    if not speakable:
        print("skip: nothing speakable after the emoji/kaomoji filter "
              "-- no model call, no audio written", file=sys.stderr)
        return 0

    lang_code = lang_to_code(args.lang) if engine == "kokoro" else "vi"
    print(f"lang={args.lang} engine={engine} voice={entry['voice']!r}")
    try:
        audio, sr = render(engine, text, entry, lang_code, args.speed, args.steps,
                           Path(args.clone_wav) if args.clone_wav else None)
    except EngineUnavailable as exc:
        raise SystemExit(f"error: {exc}") from exc
    if not getattr(audio, "size", 0):
        raise SystemExit("error: engine produced no audio (check voice/lang)")

    out = write_wav(Path(args.out), audio, sr)
    print(f"wrote {out}  [{engine}, {sr} Hz, {len(audio) / sr:.1f} s audio]")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
