#!/usr/bin/env python3
"""Generate what the Android app needs for VieNeu Nano from the Python SDK.

 - assets/voices/nano_voices.bin: the preset voices, from
   `vieneu/assets/voices_v3_nano.json` (Apache-2.0, credited in NOTICE).
   Read by NanoVoices.kt: b"VNV1", int32 header length, JSON header, then per
   voice the speaker x-vector and the style tokens as little-endian float32.
 - test vectors/synth_vectors.json: outputs of voice_fx.py and of the SDK's
   trim_and_fade, which Pcm.kt and VoiceDsp.kt must reproduce.

    pip install --no-deps vieneu==3.9.0 && pip install numpy scipy soxr
    python scripts/gen_nano_assets.py
"""
from __future__ import annotations

import base64
import importlib.util
import io
import json
import struct
import sys
from pathlib import Path

import numpy as np

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts import voice_fx  # noqa: E402

APP = REPO / "android/app/src"
VOICES = APP / "main/assets/voices/nano_voices.bin"
VECTORS = APP / "test/resources/vectors/synth_vectors.json"

SEEDS = [
    {"brightness_db": 4.0},
    {"brightness_db": -3.5, "reverb_mix": 0.3},
    {"radio": True},
    {"brightness_db": 1.3, "reverb_mix": 0.45, "radio": True},
]


def pack_voices(presets: dict) -> bytes:
    names = sorted(presets)
    first = presets[names[0]]
    rows, cols = np.asarray(first["style"]).shape
    header = json.dumps(
        {
            "names": names,
            "speaker_dim": len(first["speaker_emb"]),
            "style_rows": rows,
            "style_cols": cols,
        },
        ensure_ascii=False,
    ).encode("utf-8")
    parts = [b"VNV1", struct.pack("<i", len(header)), header]
    for name in names:
        for key in ("speaker_emb", "style"):
            parts.append(np.asarray(presets[name][key], dtype="<f4").tobytes())
    return b"".join(parts)


def test_signal() -> np.ndarray:
    """The same formula as SynthVectorsTest.signal()."""
    i = np.arange(6000, dtype=np.float64)
    x = 0.5 * np.sin(i * 0.05) + 0.4 * np.sin(i * 0.41)
    x[:1500] = 0
    x[4300:] = 0
    return x.astype(np.float32)


def sampled(y: np.ndarray) -> dict:
    return {"length": len(y), "every_37th": [round(float(v), 6) for v in y[::37]]}


def tiny_npz() -> dict:
    """An archive with every dtype NpzReader.kt supports."""
    arrays = {
        "f4": np.array([[1.5, -2.25], [0, 3e-5]], "<f4"),
        "f8": np.array([0.1, -7.0], "<f8"),
        "f2": np.array([0.5, -65504, 6e-8, 1.0], "<f2"),
        "i8": np.array(-3, "<i8"),
    }
    buf = io.BytesIO()
    np.savez_compressed(buf, **arrays)
    return {
        "base64": base64.b64encode(buf.getvalue()).decode(),
        "arrays": {
            k: {"shape": list(v.shape), "data": [float(x) for x in v.ravel()]}
            for k, v in arrays.items()
        },
    }


def synth_vectors() -> dict:
    from vieneu_utils.core_utils import trim_and_fade

    x = test_signal()
    dsp = []
    for seed in SEEDS:
        for sr in (24000, 30000):
            dsp.append({"seed": seed, "sr": sr, **sampled(voice_fx.apply_dsp_seed(x, sr, seed))})
    return {
        "schema": "vinext-voice.vectors/1",
        "kind": "synth",
        "trim_and_fade": sampled(trim_and_fade(x.copy(), 24000)),
        "dsp": dsp,
        "npz": tiny_npz(),
    }


def main() -> None:
    package = Path(importlib.util.find_spec("vieneu").origin).parent
    source = json.loads((package / "assets/voices_v3_nano.json").read_text("utf-8"))
    VOICES.write_bytes(pack_voices(source["presets"]))
    VECTORS.write_text(json.dumps(synth_vectors(), separators=(",", ":")) + "\n", "utf-8")
    for path in (VOICES, VECTORS):
        print(f"wrote {path.relative_to(REPO)} ({path.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
