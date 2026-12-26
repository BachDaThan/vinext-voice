#!/usr/bin/env python3
"""One place that knows which engine speaks which voice, and where it lives.

The registry (`voices/registry.json`) says *what* to speak; this module says
*how* to open the engine and hand it the right prompt:

    vizipvoice : ViZipVoice NAR + zero-shot clone prompts (3–8 s)
    piper-vi   : Piper VITS x_low, 16 kHz, one pass, ~100 ms/sentence
    kokoro     : Kokoro-82M (54 multilingual voices, unchanged)

Weights are looked up in this order, so the same code works on a laptop, in
Kaggle (`/kaggle/working/.cache/...`) and on the control-panel cache layout:

    1. $VINEXT_MODEL_DIR/<engine>
    2. ~/.cache/vinext-voice/models/<engine>
    3. <repo>/models/<engine>
    4. the HuggingFace cache entry of the engine's repo (snapshot_download)

Everything degrades to a clear error, never to silence: a missing engine
raises [EngineUnavailable] and the caller decides (the Android app shows a
download button; the CLI prints the exact download command).
"""
from __future__ import annotations

import json
import os
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts.vizipvoice_engine import (  # noqa: E402
    EngineUnavailable,
    ViZipVoiceEngine,
    VoicePreset,
    write_wav,
)

REGISTRY_PATH = REPO / "voices" / "registry.json"
# `rhasspy/piper-voices` ships one Vietnamese voice: vivos/x_low (16 kHz).
PIPER_VOICE_FILE = "vi/vi_VN/vivos/x_low/vi_VN-vivos-x_low.onnx"


def load_registry(path: Path = REGISTRY_PATH) -> Dict[str, Any]:
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def engine_ids() -> List[str]:
    try:
        return list(load_registry()["engines"])
    except (OSError, KeyError, json.JSONDecodeError):
        return ["piper-vi", "vizipvoice", "kokoro"]


def search_dirs(engine_id: str) -> List[Path]:
    dirs: List[Path] = []
    env = os.environ.get("VINEXT_MODEL_DIR")
    if env:
        dirs.append(Path(env) / engine_id)
    dirs.append(Path.home() / ".cache" / "vinext-voice" / "models" / engine_id)
    dirs.append(REPO / "models" / engine_id)
    return dirs


def model_dir(engine_id: str) -> Optional[Path]:
    """First directory that holds this engine's weights, or None."""
    marker = {
        "vizipvoice": "text_encoder.int8.onnx",
        "piper-vi": PIPER_VOICE_FILE.split("/")[-1],
        "kokoro": "onnx/model_uint8.onnx",
    }.get(engine_id, "")
    for base in search_dirs(engine_id):
        if (base / marker).is_file():
            return base
        nested = base / marker
        if nested.is_file():
            return base
    return None


def require_dir(engine_id: str) -> Path:
    found = model_dir(engine_id)
    if found is None:
        raise EngineUnavailable(
            f"{engine_id} weights not found in {[str(p) for p in search_dirs(engine_id)]}\n"
            f"  run: python scripts/download_models.py --engine {engine_id}")
    return found


# ------------------------------------------------------------------ vizipvoice

def open_vizipvoice(threads: int = 2, steps: int = 8) -> ViZipVoiceEngine:
    return ViZipVoiceEngine(require_dir("vizipvoice"), threads=threads, steps=steps)


def preset_for(engine: ViZipVoiceEngine, entry: Optional[Dict[str, Any]],
               clone_wav: Optional[Path] = None,
               clone_text: Optional[str] = None) -> VoicePreset:
    """Resolve a registry voice to a ZipVoice prompt.

    Three sources, in order: an explicit clone clip (3–8 s), a clip the user
    recorded earlier (`<cache>/clones/<voice>.wav` + `.txt`), or one of the 30
    reference voices shipped with the model (`preset_index`).
    """
    if clone_wav is not None:
        return VoicePreset.from_wav(clone_wav.stem, Path(clone_wav), clone_text)
    name = (entry or {}).get("voice", "preset")
    clone_dir = Path.home() / ".cache" / "vinext-voice" / "clones"
    user_clip = clone_dir / f"{name}.wav"
    if user_clip.is_file():
        return VoicePreset.from_wav(name, user_clip)
    voices = sorted((engine.dir / "voices").glob("*.wav"))
    if not voices:
        raise EngineUnavailable(f"no reference voices under {engine.dir / 'voices'}")
    index = int((entry or {}).get("preset_index", 0)) % len(voices)
    return VoicePreset.from_wav(voices[index].stem, voices[index])


# ------------------------------------------------------------------- piper/kokoro

def open_piper(threads: int = 2):
    from scripts.piper_engine import PiperEngine

    base = require_dir("piper-vi")
    model = base / PIPER_VOICE_FILE.split("/")[-1]
    if not model.is_file():
        model = next(base.rglob("vi_VN-vivos-x_low.onnx"))
    return PiperEngine(model, threads=threads)


def open_kokoro(lang_code: str = "a"):
    try:
        from kokoro import KPipeline
    except Exception as exc:  # noqa: BLE001
        raise EngineUnavailable("kokoro is not installed (pip install kokoro==0.9.4)") from exc
    return KPipeline(lang_code=lang_code)


# ---------------------------------------------------------------------- facade

def voices(engine_id: str) -> List[Dict[str, Any]]:
    return [v for v in load_registry()["voices"] if v["engine"] == engine_id]


def find_voice(registry: Dict[str, Any], voice_arg: Optional[str],
               engine_id: Optional[str] = None) -> Dict[str, Any]:
    """Resolve a registry id, a voice key, a display name, or a legacy alias."""
    if voice_arg is None:
        default = registry["defaults"].get("vi")
        for entry in registry["voices"]:
            if entry["id"] == default:
                return entry
        raise EngineUnavailable("registry has no default Vietnamese voice")
    for entry in registry["voices"]:
        if entry["id"] == voice_arg:
            return entry
    for entry in registry["voices"]:
        if voice_arg in (entry.get("voice"), entry.get("name")):
            if engine_id is None or entry["engine"] == engine_id:
                return entry
    for entry in registry["voices"]:
        if voice_arg in entry.get("aliases", ()):  # vieneu-* ids still resolve
            return entry
    raise SystemExit(f"error: unknown voice {voice_arg!r} (see --list-voices)")


def synthesize(text: str, engine: str = "vizipvoice", voice: Optional[str] = None,
               out: Path = Path("outputs/vi.wav"), steps: int = 8,
               speed: float = 1.0, clone_wav: Optional[Path] = None,
               clone_text: Optional[str] = None) -> bytes:
    """Render [text] and return the WAV bytes (also written to [out])."""
    registry = load_registry()
    engine_id = engine
    if engine_id == "turbo":  # accept the retired names for one release
        engine_id = "vizipvoice"
    elif engine_id == "nano":
        engine_id = "piper-vi"

    if engine_id == "piper-vi":
        piper = open_piper()
        audio = piper.synthesize(text, speed=speed)
        write_wav(Path(out), audio, piper.sample_rate)
        return Path(out).read_bytes()

    if engine_id == "vizipvoice":
        vox = open_vizipvoice(steps=steps)
        entry = find_voice(registry, voice, "vizipvoice")
        prompt = preset_for(vox, entry, clone_wav, clone_text)
        audio = vox.synthesize(text, prompt, speed=speed)
        write_wav(Path(out), audio, 24000)
        return Path(out).read_bytes()

    raise EngineUnavailable(f"engine {engine!r} is not a Vietnamese TTS engine "
                            f"(choose from vizipvoice, piper-vi)")
