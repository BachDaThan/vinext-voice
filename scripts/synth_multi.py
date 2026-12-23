#!/usr/bin/env python3
"""Multilingual synthesis with Kokoro (real KPipeline API, offline after download).

Languages (KPipeline lang_code, mapped from full tags for convenience):
    en-US/a, en-GB/b, es/e, fr/f, hi/h, it/i, pt-BR/p, ja/j, zh/z
    (ja needs: pip install 'misaki[ja]'   zh needs: pip install 'misaki[zh]')
Non-English fallback also needs espeak-ng:  apt-get install espeak-ng

Examples
--------
    python scripts/synth_multi.py --list-voices
    python scripts/synth_multi.py --lang en --text "Hello from Vinext Voice."
    python scripts/synth_multi.py --lang ja --voice jf_alpha --text "こんにちは。"
    python scripts/synth_multi.py --lang en --file chapter.txt --speed 1.1 \
        --out outputs/chapter.wav
"""

from __future__ import annotations

import argparse
import json
import sys
import wave
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

REGISTRY_PATH = REPO / "voices" / "registry.json"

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


def load_registry() -> Dict[str, Any]:
    with open(REGISTRY_PATH, encoding="utf-8") as fh:
        return json.load(fh)


def lang_to_code(lang: str) -> str:
    code = LANG_TO_CODE.get(lang.strip().lower())
    if code is None:
        known = sorted({k for k in LANG_TO_CODE if len(k) > 1})
        raise SystemExit(f"error: unsupported lang {lang!r}; supported: {known}")
    return code


def _lang_matches(entry_lang: str, wanted: str) -> bool:
    e, w = entry_lang.lower(), wanted.lower()
    return e == w or e.startswith(w + "-") or w.startswith(e + "-")


def default_voice_for(registry: Dict[str, Any], lang: str) -> str:
    default_id = registry.get("defaults", {}).get(lang.lower())
    if default_id:
        for entry in registry["voices"]:
            if entry["id"] == default_id:
                return entry["voice"]
    for entry in registry["voices"]:
        if entry["engine"] == "kokoro" and _lang_matches(entry["lang"], lang):
            return entry["voice"]
    raise SystemExit(
        f"error: no kokoro voice for lang {lang!r} in registry (see --list-voices)"
    )


def read_text(args: argparse.Namespace) -> str:
    if args.text is not None:
        return args.text
    if args.file is not None:
        return Path(args.file).read_text(encoding="utf-8")
    raise SystemExit("error: provide --text or --file (or use --list-voices)")


def synthesize(text: str, lang_code: str, voice: str, speed: float, out_path: Path) -> None:
    # Emoji/kaomoji pre-pass (disaster 1): safe skip before torch loads.
    from scripts.vi_text import prepare_text

    text, speakable = prepare_text(text)
    if not speakable:
        print(
            "skip: nothing speakable after emoji/kaomoji filter "
            "-- no model call, no audio written",
            file=sys.stderr,
        )
        return

    import numpy as np

    from kokoro import KPipeline  # lazy: pulls torch, only needed when synthesizing

    pipeline = KPipeline(lang_code=lang_code)
    generator = pipeline(text, voice=voice, speed=speed, split_pattern=r"\n+")
    pieces: List[Any] = []
    for result in generator:
        audio = result.audio
        if audio is None:
            continue
        pieces.append(np.asarray(audio, dtype=np.float32))
    if not pieces:
        raise SystemExit("error: engine produced no audio (check voice/lang)")
    joined = np.concatenate(pieces)
    # 16-bit mono PCM @ 24 kHz — the rate KPipeline outputs.
    pcm = np.clip(joined, -1.0, 1.0)
    pcm = (pcm * 32767.0).astype("<i2")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(24000)
        wf.writeframes(pcm.tobytes())
    print(
        f"wrote {out_path}  [kokoro lang={lang_code}, voice={voice!r}, "
        f"{len(joined) / 24000:.1f} s audio]"
    )


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Multilingual TTS via Kokoro")
    src = parser.add_mutually_exclusive_group(required=False)
    src.add_argument("--text", help="text to synthesize")
    src.add_argument("--file", help="UTF-8 text file to synthesize")
    parser.add_argument("--lang", help="language tag (en, en-US, ja, zh, es, ...)")
    parser.add_argument("--voice", default=None,
                        help="kokoro voice id, e.g. af_heart (default: registry default)")
    parser.add_argument("--speed", type=float, default=1.0, help="speaking rate")
    parser.add_argument("--out", default="outputs/multi.wav", help="output WAV path")
    parser.add_argument("--list-voices", action="store_true",
                        help="list kokoro voices from the registry and exit")
    args = parser.parse_args(argv)

    registry = load_registry()

    if args.list_voices:
        current = None
        for entry in registry["voices"]:
            if entry["engine"] != "kokoro":
                continue
            if entry["lang"] != current:
                current = entry["lang"]
                print(f"-- {current} --")
            print(f"  {entry['voice']:16s} {entry['gender']:6s} {entry['name']}")
        return 0

    if not args.lang:
        raise SystemExit("error: --lang is required (or use --list-voices)")
    lang_code = lang_to_code(args.lang)
    voice = args.voice or default_voice_for(registry, args.lang)
    text = read_text(args)
    print(f"lang={args.lang} -> code={lang_code} voice={voice!r}")
    synthesize(text, lang_code, voice, args.speed, Path(args.out))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
