#!/usr/bin/env python3
"""Download Kokoro and render reference audio with Python.

KokoroModelParityTest.kt then does the same on the same weights and compares.
Needs access to huggingface.co, so it runs in GitHub Actions.

    pip install numpy onnxruntime==1.20.0 huggingface_hub
    python scripts/kokoro_reference.py OUT_DIR
"""
from __future__ import annotations

import json
import shutil
import sys
from pathlib import Path

import numpy as np

REPO = "onnx-community/Kokoro-82M-v1.0-ONNX"
REVISION = "1939ad2a8e416c0acfeecc08a694d14ef25f2231"  # as in EngineCatalog.kt
MODEL = "model_uint8.onnx"
CASES = [
    {"phonemes": "həlˈO ðˈɛɹ, mI nˈAm ɪz ˈæləs.", "voice": "af_heart", "speed": 1.0},
    {"phonemes": "kʲoː βa toːkʲoː e ikʲi maɕita.", "voice": "jf_alpha", "speed": 1.25},
    {"phonemes": "ni↓xau↓, ʂɨ↘ʨje↘!", "voice": "zf_xiaobei", "speed": 0.8},
]


def main(out: Path) -> None:
    import onnxruntime as ort
    from huggingface_hub import hf_hub_download

    out.mkdir(parents=True, exist_ok=True)

    def fetch(path: str) -> Path:
        return Path(shutil.copy(hf_hub_download(REPO, path, revision=REVISION), out / Path(path).name))

    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    session = ort.InferenceSession(str(fetch(f"onnx/{MODEL}")), options)
    vocab = json.loads(fetch("tokenizer.json").read_text("utf-8"))["model"]["vocab"]
    for i, case in enumerate(CASES):
        # As in kokoro's KPipeline: the style row of the utterance length.
        ids = [vocab[c] for c in case["phonemes"] if c in vocab]
        styles = np.fromfile(fetch(f"voices/{case['voice']}.bin"), "<f4").reshape(-1, 1, 256)
        wav = session.run(None, {
            "input_ids": np.array([[0, *ids, 0]], np.int64),
            "style": styles[len(ids) - 1],
            "speed": np.array([case["speed"]], np.float32),
        })[0][0]
        case["wav"] = f"case{i}.f32"
        wav.astype("<f4").tofile(out / case["wav"])
        print(f"case {i}: {len(wav) / 24000:.2f} s, {len(ids)} of {len(case['phonemes'])} symbols")
    (out / "cases.json").write_text(json.dumps(CASES, ensure_ascii=False), "utf-8")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
