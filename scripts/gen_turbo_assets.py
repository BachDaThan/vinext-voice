#!/usr/bin/env python3
"""Pack the VieNeu Turbo preset voices for the Android app.

Reads `vieneu/assets/voices_v3_turbo.json` (Apache-2.0, credited in NOTICE) and
writes assets/voices/turbo_voices.bin, read by TurboVoices.kt: b"VTV1", int32
header length, JSON header, then per voice the speaker x-vector as
little-endian float32 and the reference codec frames as uint16.

    pip install --no-deps vieneu==3.9.0 && pip install numpy
    python scripts/gen_turbo_assets.py
"""
from __future__ import annotations

import importlib.util
import json
import struct
from pathlib import Path

import numpy as np

REPO = Path(__file__).resolve().parent.parent
VOICES = REPO / "android/app/src/main/assets/voices/turbo_voices.bin"


def pack_voices(presets: dict) -> bytes:
    names = sorted(presets)
    codes = {name: np.asarray(presets[name]["codes"]) for name in names}
    header = json.dumps(
        {
            "speaker_dim": len(presets[names[0]]["speaker_emb"]),
            "codebooks": codes[names[0]].shape[1],
            "voices": [{"name": n, "frames": len(codes[n])} for n in names],
        },
        ensure_ascii=False,
    ).encode("utf-8")
    parts = [b"VTV1", struct.pack("<i", len(header)), header]
    for name in names:
        parts.append(np.asarray(presets[name]["speaker_emb"], "<f4").tobytes())
        parts.append(codes[name].astype("<u2").tobytes())
    return b"".join(parts)


def main() -> None:
    package = Path(importlib.util.find_spec("vieneu").origin).parent
    source = json.loads((package / "assets/voices_v3_turbo.json").read_text("utf-8"))
    VOICES.write_bytes(pack_voices(source["presets"]))
    print(f"wrote {VOICES.relative_to(REPO)} ({VOICES.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
