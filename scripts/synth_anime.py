#!/usr/bin/env python3
"""Anime-character voice reading Vietnamese text — VieNeu instant cloning.

Pipeline (verified against vieneu 3.9.0 wheel — real signatures, not memory):

    Vietnamese text ──chunk(≤240, sentence-aware)──► Vieneu.infer(
                                                       text=chunk,
                                                       ref_audio=<3-8s anime clip>,
                                                       denoise=True)  ──► WAV

The reference clip supplies the *timbre* (an anime character's voice); the
text supplies the language — so the output is that character reading your
Vietnamese script. Emotion cues ([cười] [thở dài] [hắng giọng]) pass through
for extra expressiveness.

Three approaches compared (docs/ANIME.md has the full table):

  A. VieNeu instant cloning — CHOSEN: Apache-2.0, no extra deps, verified API
     (infer(ref_audio=..., denoise=True), add_voice(save=True)), works with
     any 3-8 s reference clip.
  B. RVC (MIT) post-conversion — stronger character style, but needs a model
     trained on <=10 min of character audio; external tool, documented as a
     pipeline step, not bundled.
  C. Seed-VC (GPL-3.0), so-vits-svc (AGPL-3.0), XTTS/viXTTS (CPML,
     non-commercial) — license-excluded.

Examples
--------
    python scripts/synth_anime.py --ref refs/char.wav \
        --text "Đây là tớ đây! [cười] Mời bạn nghe thử nhé."
    # register once (save=True persists for later sessions), reuse by name:
    python scripts/synth_anime.py --ref refs/char.wav --name "Co dau nho" \
        --save-voice --text "Xin chào!"
    python scripts/synth_anime.py --name "Co dau nho" --text "Lần sau gặp lại nhé."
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
    find_pitfalls,
    prepare_text,
)
from scripts.audio_qc import render_with_qc  # noqa: E402

REGISTRY_PATH = REPO / "voices" / "registry.json"
SILENCE_SECONDS = 0.30
# VieNeu docs: reference clip 3-8 s, one speaker, as clean as possible.
REF_MIN_SECONDS = 3.0
REF_MAX_SECONDS = 8.0


def load_registry() -> Dict[str, Any]:
    with open(REGISTRY_PATH, encoding="utf-8") as fh:
        return json.load(fh)


def read_text(args: argparse.Namespace) -> str:
    if args.text is not None:
        return args.text
    if args.file is not None:
        return Path(args.file).read_text(encoding="utf-8")
    raise SystemExit("error: provide --text or --file")


def check_ref(path: str) -> Path:
    ref = Path(path)
    if not ref.is_file():
        raise SystemExit(f"error: reference clip not found: {ref}")
    try:
        import soundfile as sf

        seconds = sf.info(str(ref)).duration
    except Exception:
        # soundfile ships with vieneu; if probing fails the engine still
        # validates the clip itself — don't block here.
        return ref
    if seconds < REF_MIN_SECONDS:
        print(
            f"warning: ref clip is {seconds:.1f}s (< {REF_MIN_SECONDS:.0f}s) — "
            "VieNeu expects 3-8 s; similarity may be weak",
            file=sys.stderr,
        )
    if seconds > REF_MAX_SECONDS:
        print(
            f"warning: ref clip is {seconds:.1f}s (> {REF_MAX_SECONDS:.0f}s) — "
            "engine trims to 8s automatically",
            file=sys.stderr,
        )
    return ref


def synthesize(
    text: str,
    out_path: Path,
    *,
    mode: str,
    limit: int,
    ref_audio: Optional[Path] = None,
    register_name: Optional[str] = None,
    register_save: bool = False,
    preset_voice: Optional[str] = None,
    ref_text: Optional[str] = None,
    no_denoise: bool = False,
) -> None:
    """One engine lifecycle: optional add_voice() then infer() then save().

    Registration and inference MUST share the instance: add_voice(save=False)
    only lives in memory, so a close() between the two would drop the voice.
    """
    # Emoji/kaomoji pre-pass (disaster 1) -- safe skip BEFORE the heavy
    # vientue import so an emoji-only line never even loads the engine.
    text, speakable = prepare_text(text)
    if not speakable:
        print(
            "skip: nothing speakable after emoji/kaomoji filter "
            "-- no model call, no audio written",
            file=sys.stderr,
        )
        return

    import numpy as np

    from vieneu import Vieneu  # lazy: heavy import, only when synthesizing

    text = expand_pronunciation(text)  # HP -> "hát pê" ... before G2P
    chunks = chunk_text(text, limit=limit)
    if not chunks:
        raise SystemExit("error: empty text after normalization")

    engine = Vieneu(mode=mode)
    try:
        if register_name and ref_audio is not None:
            engine.add_voice(
                register_name,
                str(ref_audio),
                denoise=not no_denoise,
                description=f"Character clone from {ref_audio.name}",
                save=register_save,
            )
            print(f"registered voice {register_name!r}"
                  + (" (saved)" if register_save else " (session only)"))
            voice: Optional[str] = register_name
            clone_ref: Optional[str] = None
        elif ref_audio is not None:
            voice = preset_voice  # None → infer() uses ref_audio directly
            clone_ref = str(ref_audio)
        else:
            voice = preset_voice
            clone_ref = None

        if voice is None and clone_ref is None:
            raise SystemExit("error: nothing to synthesize with (no ref/voice)")

        sample_rate = 48000 if mode == "v3turbo" else 24000
        silence = np.zeros(int(SILENCE_SECONDS * sample_rate), dtype=np.float32)
        pieces: List[Any] = []
        started = time.time()
        for i, chunk in enumerate(chunks):
            kwargs: Dict[str, Any] = {"text": chunk}
            if voice is not None:
                kwargs["voice"] = voice
            if clone_ref is not None:
                kwargs["ref_audio"] = clone_ref
                kwargs["denoise"] = not no_denoise
                if ref_text:
                    kwargs["ref_text"] = ref_text
            audio = np.asarray(engine.infer(**kwargs))
            pieces.append(audio)
            if i < len(chunks) - 1:
                pieces.append(silence)
            print(f"  chunk {i + 1}/{len(chunks)} ({len(chunk)} chars) ok")

        joined = np.concatenate(pieces)
        # Audio QC (same contract as synth_vi): self-heal clipping once,
        # warn on anything else — never write a broken file silently.
        import sys as _sys
        _qc_in = np.asarray(joined, dtype=np.float64)
        _healed, _rep = render_with_qc(
            lambda: _qc_in, sample_rate, expected_chars=len(text),
        )
        if not _rep.ok:
            print(f"WARNING audio QC: {_rep}", file=_sys.stderr)
        joined = np.asarray(_healed, dtype=joined.dtype)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        engine.save(joined, str(out_path))
        elapsed = time.time() - started
        source = (f"clone:{ref_audio.name}" if clone_ref
                  else f"voice:{voice}")
        print(
            f"wrote {out_path}  [{mode}, {source}, "
            f"{len(joined) / sample_rate:.1f} s audio, {elapsed:.1f} s compute]"
        )
    finally:
        engine.close()


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Anime-character voice reading Vietnamese (VieNeu cloning)"
    )
    src = parser.add_mutually_exclusive_group(required=False)
    src.add_argument("--text", help="Vietnamese text to read")
    src.add_argument("--file", help="UTF-8 text file")
    parser.add_argument("--ref", default=None,
                        help="reference clip: 3-8s, single speaker (anime character)")
    parser.add_argument("--ref-text", default=None,
                        help="transcript of the reference clip (improves enrolment)")
    parser.add_argument("--name", default=None,
                        help="register the ref under this name / reuse it later")
    parser.add_argument("--save-voice", action="store_true",
                        help="persist the named voice across sessions "
                             "(requires --name + --ref; uses add_voice(save=True))")
    parser.add_argument("--preset-voice", default=None,
                        help="use a registry preset instead of cloning")
    parser.add_argument("--engine", choices=["turbo", "nano"], default="turbo")
    parser.add_argument("--limit", type=int, default=240)
    parser.add_argument("--no-denoise", action="store_true",
                        help="skip reference denoising (only if clip is already clean)")
    parser.add_argument("--out", default="outputs/anime.wav")
    parser.add_argument("--list-voices", action="store_true",
                        help="list Vietnamese preset voices (cloning needs --ref)")
    args = parser.parse_args(argv)

    registry = load_registry()
    engine_key = "vieneu-turbo" if args.engine == "turbo" else "vieneu-nano"

    if args.list_voices:
        for entry in registry["voices"]:
            if entry["engine"] == engine_key:
                print(f"{entry['id']:34s} {entry.get('description', '')}")
        return 0

    if not (args.ref or args.name or args.preset_voice):
        raise SystemExit(
            "error: provide --ref <clip.wav> (clone a character), "
            "--name <registered voice>, or --preset-voice"
        )
    if args.save_voice and not (args.name and args.ref):
        raise SystemExit("error: --save-voice requires --name and --ref")
    if args.ref and args.preset_voice:
        raise SystemExit("error: --ref (clone) and --preset-voice are mutually exclusive")
    if args.name and args.preset_voice and not args.ref:
        raise SystemExit("error: --name (registered voice) and --preset-voice are "
                         "mutually exclusive")

    text = read_text(args)
    for warning in find_pitfalls(text):
        print(f"warning: {warning}", file=sys.stderr)

    ref = check_ref(args.ref) if args.ref else None
    # Voice source: registration (ref+name) > bare ref (direct clone) >
    # registered name > registry preset.
    voice_source = args.preset_voice or (args.name if not ref else None)

    synthesize(
        text,
        Path(args.out),
        mode=f"v3{args.engine}",
        limit=args.limit,
        ref_audio=ref,
        register_name=args.name if ref else None,
        register_save=bool(args.save_voice),
        preset_voice=voice_source,
        ref_text=args.ref_text,
        no_denoise=args.no_denoise,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
