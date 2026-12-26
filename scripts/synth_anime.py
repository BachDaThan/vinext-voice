#!/usr/bin/env python3
"""Anime-character voice reading Vietnamese — ViZipVoice zero-shot cloning.

    Vietnamese text ──chunk(≤240, sentence-aware)──► ViZipVoice NAR
                                                      + 3–8 s reference clip
                                                      ──► 24 kHz WAV

The reference clip supplies the *timbre* (an anime character's voice), the text
supplies the language, so the output is that character reading your Vietnamese
script. Emotion cues ([cười], [thở dài], [hắng giọng]) pass through for extra
expressiveness; the apno-anime tone-colour pass is optional and runs through the
ViNext core (scripts/native_sdk.py) when it is built.

Approaches compared (docs/ANIME.md keeps the table):

  A. ViZipVoice zero-shot cloning — CHOSEN: Apache-2.0, no training, 3–8 s clip,
     Non-Autoregressive so a sentence renders in well under a second.
  B. RVC (MIT) post-conversion — stronger character style, but needs a model
     trained on ≤10 min of character audio; documented as a pipeline step.
  C. Seed-VC (GPL-3.0), so-vits-svc (AGPL-3.0), XTTS/viXTTS (CPML) — excluded.

Examples
--------
    python scripts/synth_anime.py --ref refs/char.wav --ref-text "..." \\
        --text "Đây là tớ đây! [cười] Mời bạn nghe thử nhé."
    python scripts/synth_anime.py --ref refs/char.wav --name "Co dau nho" \\
        --save-voice --text "Xin chào!"
    python scripts/synth_anime.py --name "Co dau nho" --text "Lần sau gặp lại nhé."
"""

from __future__ import annotations

import argparse
import shutil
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
    open_vizipvoice,
    preset_for,
)
from scripts.vi_text import chunk_text, find_pitfalls, prepare_text  # noqa: E402
from scripts.vizipvoice_engine import VoicePreset, write_wav  # noqa: E402

CLONE_DIR = Path.home() / ".cache" / "vinext-voice" / "clones"
SILENCE_SECONDS = 0.30
REF_MIN_SECONDS = 3.0
REF_MAX_SECONDS = 8.0


def read_text(args: argparse.Namespace) -> str:
    if args.text is not None:
        return args.text
    if args.file is not None:
        return Path(args.file).read_text(encoding="utf-8")
    raise SystemExit("error: provide --text or --file")


def check_ref(path: str) -> Path:
    """Validate the reference clip before any engine is loaded."""
    ref = Path(path)
    if not ref.is_file():
        raise SystemExit(f"error: reference clip not found: {ref}")
    try:
        with __import__("wave").open(str(ref), "rb") as wf:
            seconds = wf.getnframes() / float(wf.getframerate())
    except Exception:  # not a RIFF WAV: the engine will reject it properly
        return ref
    if seconds < REF_MIN_SECONDS:
        print(f"warning: ref clip is {seconds:.1f}s (< {REF_MIN_SECONDS:.0f}s) — "
              f"ViZipVoice expects 3-8 s; similarity may be weak", file=sys.stderr)
    if seconds > REF_MAX_SECONDS:
        print(f"warning: ref clip is {seconds:.1f}s (> {REF_MAX_SECONDS:.0f}s) — "
              f"it will be rejected; trim it first", file=sys.stderr)
    return ref


def register_voice(name: str, ref: Path, transcript: Optional[str]) -> Path:
    """Persist a clip (+ transcript) as a reusable named clone."""
    CLONE_DIR.mkdir(parents=True, exist_ok=True)
    dst = CLONE_DIR / f"{name}.wav"
    shutil.copyfile(ref, dst)
    text = transcript
    if text is None:
        sidecar = ref.with_suffix(".txt")
        text = sidecar.read_text(encoding="utf-8").strip() if sidecar.is_file() else ""
    if not text:
        raise SystemExit("error: --ref-text (or a .txt sidecar) is required to store a clone")
    dst.with_suffix(".txt").write_text(text, encoding="utf-8")
    print(f"registered clone {name!r} -> {dst}")
    return dst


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


def tone_colour(audio: np.ndarray, sr: int, ref: Optional[Path], strength: float) -> np.ndarray:
    """Optional spectral recolouring through the ViNext core (no-op when absent)."""
    if ref is None or strength <= 0:
        return audio
    try:
        from scripts import native_sdk
    except Exception:
        return audio
    lib = native_sdk.library()
    if lib is None:
        print("note: libvinext_voice_sdk.so not built — skipping native tone-colour",
              file=sys.stderr)
        return audio
    import wave

    with wave.open(str(ref), "rb") as wf:
        ref_pcm = np.frombuffer(wf.readframes(wf.getnframes()), dtype="<i2")
    pcm = np.clip(np.asarray(audio, dtype=np.float64), -1, 1)
    pcm16 = (pcm * 32767).astype(np.int16)
    out = lib.tone_color(ref_pcm, pcm16, sr, strength)
    if out is None or out.size == 0:
        return audio
    return (out.astype(np.float32) / 32768.0)[:audio.size]


def synthesize(text: str, out_path: Path, *, ref_audio: Optional[Path],
               register_name: Optional[str], register_save: bool,
               preset_voice: Optional[str], ref_text: Optional[str],
               steps: int, speed: float, limit: int,
               tone_strength: float = 0.0) -> None:
    registry = load_registry()
    started = time.time()

    # Nothing speakable -> no engine import, no file written (disaster 1).
    cleaned, speakable = prepare_text(text)
    if not speakable:
        raise SystemExit("error: nothing speakable after normalization")
    chunks = [c for c in chunk_text(cleaned, limit) if c.strip()]
    if not chunks:
        raise SystemExit("error: nothing speakable after normalization")

    engine = open_vizipvoice(steps=steps)
    clone_path = ref_audio
    if ref_audio is not None and register_name:
        stored = register_voice(register_name, ref_audio, ref_text)
        if register_save:
            clone_path = stored
    if clone_path is None and register_name:
        candidate = CLONE_DIR / f"{register_name}.wav"
        if candidate.is_file():
            clone_path = candidate
        else:
            raise SystemExit(f"error: no registered clone named {register_name!r}")
    entry = find_voice(registry, preset_voice, "vizipvoice") if (
        preset_voice or clone_path is None) else None
    prompt = preset_for(engine, entry, clone_path, ref_text)

    pieces = [engine.synthesize(c, prompt, speed=speed) for c in chunks]
    joined = join_pieces(pieces, 24000)
    if tone_strength > 0:
        joined = tone_colour(joined, 24000, clone_path, tone_strength)

    healed, report = render_with_qc(lambda: np.asarray(joined, dtype=np.float64),
                                    24000, expected_chars=len(text))
    if not report.ok:
        print(f"WARNING audio QC: {report}", file=sys.stderr)
    elif report.metrics.get("attempts", 1) > 1:
        print(f"  audio QC self-heal: {report}")

    write_wav(out_path, np.asarray(healed, dtype=np.float32), 24000)
    source = f"clone:{prompt.name}" if clone_path else f"preset:{entry['name']}"
    print(f"wrote {out_path}  [{source}, {len(healed) / 24000:.1f} s audio, "
          f"{time.time() - started:.1f} s compute]")


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Anime-character voice reading Vietnamese (ViZipVoice cloning)")
    src = parser.add_mutually_exclusive_group(required=False)
    src.add_argument("--text", help="Vietnamese text to read")
    src.add_argument("--file", help="UTF-8 text file")
    parser.add_argument("--ref", default=None,
                        help="reference clip: 3-8 s, single speaker (anime character)")
    parser.add_argument("--ref-text", default=None,
                        help="transcript of the reference clip (needed for cloning)")
    parser.add_argument("--name", default=None,
                        help="register the ref under this name / reuse it later")
    parser.add_argument("--save-voice", action="store_true",
                        help="store the named clone in ~/.cache/vinext-voice/clones")
    parser.add_argument("--preset-voice", default=None,
                        help="use a registry preset instead of cloning")
    parser.add_argument("--steps", type=int, default=8,
                        help="flow-matching steps (4 = fastest, 8 = default)")
    parser.add_argument("--speed", type=float, default=1.0)
    parser.add_argument("--tone", type=float, default=0.0,
                        help="0..1 spectral tone-colour strength from the ref clip "
                             "(needs the built native core)")
    parser.add_argument("--limit", type=int, default=240)
    parser.add_argument("--out", default="outputs/anime.wav")
    parser.add_argument("--list-voices", action="store_true",
                        help="list Vietnamese preset voices (cloning needs --ref)")
    args = parser.parse_args(argv)

    if args.list_voices:
        for entry in load_registry()["voices"]:
            if entry["engine"] == "vizipvoice":
                print(f"{entry['id']:30s} {entry.get('description', '')}")
        return 0

    if not (args.ref or args.name or args.preset_voice):
        raise SystemExit("error: provide --ref <clip.wav> (clone a character), "
                         "--name <registered voice>, or --preset-voice")
    if args.save_voice and not (args.name and args.ref):
        raise SystemExit("error: --save-voice requires --name and --ref")
    if args.ref and args.preset_voice:
        raise SystemExit("error: --ref (clone) and --preset-voice are mutually exclusive")

    text = read_text(args)
    for warning in find_pitfalls(text):
        print(f"warning: {warning}", file=sys.stderr)
    ref = check_ref(args.ref) if args.ref else None
    try:
        synthesize(text, Path(args.out), ref_audio=ref,
                   register_name=args.name if ref else None,
                   register_save=bool(args.save_voice),
                   preset_voice=args.preset_voice if not ref else None,
                   ref_text=args.ref_text, steps=args.steps, speed=args.speed,
                   limit=args.limit, tone_strength=args.tone)
    except EngineUnavailable as exc:
        raise SystemExit(f"error: {exc}") from exc
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
