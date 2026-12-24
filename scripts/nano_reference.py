#!/usr/bin/env python3
"""Download VieNeu Nano and render reference audio with the Python SDK.

NanoModelParityTest.kt then renders the same phonemes from the same noise on
the same weights and compares. Needs access to huggingface.co, so it runs in
GitHub Actions rather than in the regular test suite.

    pip install --no-deps vieneu==3.9.0
    pip install sea-g2p numpy onnxruntime==1.20.0 huggingface_hub
    python scripts/nano_reference.py OUT_DIR
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np

CASES = [
    {"text": "Xin chào các bạn, hôm nay trời đẹp quá.", "voice": "Minh Quân"},
    {"text": "Hắn nói: \"Ngươi là ai?\"", "voice": "Mai Anh"},
    {"text": "Có 42 học sinh trong lớp, tổng cộng 1.500.000đ.", "voice": "Adam",
     "steps": 8, "sway": -1.0},
]
NOISE_SEED = 7
REVISION = "58743fbdfbc6675cfdbe7b6f6d75489660cb16d9"  # as in EngineCatalog.kt
NOISE_SIZE = 144 * 240  # 15 s, the longest chunk


def main(out: Path) -> None:
    from huggingface_hub import hf_hub_download
    from vieneu.v3nano import _GRAPH_FILES, _NANO_REPO, OnnxV3NanoEngine
    from vieneu_utils.phonemize_text import (
        normalize_to_chunks_v3_with_gaps, phonemize_text_with_emotions,
    )

    import vieneu

    out.mkdir(parents=True, exist_ok=True)
    for name in _GRAPH_FILES:
        hf_hub_download(_NANO_REPO, name, revision=REVISION, local_dir=out)
    engine = OnnxV3NanoEngine(local_dir=str(out), threads=2)
    presets = json.loads(
        (Path(vieneu.__file__).parent / "assets/voices_v3_nano.json").read_text("utf-8"),
    )["presets"]

    # infer() draws the latent from this generator, so its prefix is the noise.
    noise = np.random.default_rng(NOISE_SEED).standard_normal(NOISE_SIZE)
    noise.astype("<f4").tofile(out / "noise.f32")

    manifest = []
    for i, case in enumerate(CASES):
        chunks, _ = normalize_to_chunks_v3_with_gaps(case["text"], max_chars=140)
        assert len(chunks) == 1, chunks
        phonemes = phonemize_text_with_emotions(chunks[0])
        voice = presets[case["voice"]]
        wav = engine.infer(
            phonemes, voice["speaker_emb"], np.asarray(voice["style"]),
            steps=case.get("steps", 16), sway=case.get("sway", 0.0), seed=NOISE_SEED,
        )
        wav.astype("<f4").tofile(out / f"case{i}.f32")
        manifest.append({**case, "phonemes": phonemes, "wav": f"case{i}.f32"})
        print(f"case {i}: {len(wav) / 24000:.2f} s  {phonemes}")
    (out / "cases.json").write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
