#!/usr/bin/env python3
"""Download VieNeu Turbo and render reference audio with the Python SDK.

TurboModelParityTest.kt then speaks the same text on the same weights and
compares what goes into the networks and what comes out of them.
Needs access to huggingface.co, so it runs in GitHub Actions.

    pip install --no-deps vieneu==3.9.0
    pip install sea-g2p numpy onnxruntime==1.20.0 huggingface_hub "tokenizers<1"
    python scripts/turbo_reference.py OUT_DIR
"""
from __future__ import annotations

import json
import shutil
import sys
from pathlib import Path

import numpy as np

# As in EngineCatalog.kt.
REVISION = "b5daee790bf7f94da74232259b4d8388dd2b80a7"
CODEC_REVISION = "ceff0d0749bfb3fa2d61149794ec6feef0d1e1ae"

CASES = [
    {"text": "Xin chào các bạn, hôm nay trời đẹp quá.", "voice": "Hải Đăng"},
    {"text": "Có 42 học sinh trong lớp, tổng cộng 1.500.000đ.", "voice": "Mai Anh"},
    {"text": "Hắn nói [thở dài] rồi đi thẳng vào nhà.", "voice": "Adam"},
]


def main(out: Path) -> None:
    from huggingface_hub import hf_hub_download
    from vieneu._v3_turbo_engine import onnx_runtime_lite as sdk
    from vieneu_utils.phonemize_text import (
        normalize_to_chunks_v3_with_gaps, phonemize_text_with_emotions,
    )

    import vieneu

    out.mkdir(parents=True, exist_ok=True)
    for name in sdk._GRAPH_FILES:
        path = hf_hub_download(sdk._V3_REPO, name, subfolder="onnx_int8", revision=REVISION)
        shutil.copy(path, out / name)
    for name in sdk._CODEC_FILES:
        if "encode" not in name:
            shutil.copy(hf_hub_download(sdk._CODEC_REPO, name, revision=CODEC_REVISION), out / name)
    engine = sdk.OnnxV3LiteEngine(onnx_dir=str(out), codec_dir=str(out), threads=2)
    presets = json.loads(
        (Path(vieneu.__file__).parent / "assets/voices_v3_turbo.json").read_text("utf-8"),
    )["presets"]

    # The model feeds on its own output and its weights are int8, so the smallest
    # rounding error grows until a code flips and changes everything after it. The
    # test therefore replays these inputs and codes.
    inputs: list[np.ndarray] = []

    class Recorder:
        def __init__(self, session, name):
            self.session, self.name = session, name

        def run(self, outputs, feed):
            inputs.append(np.ravel(feed[self.name]).astype("<f4"))
            return self.session.run(outputs, feed)

    engine.sess_pre = Recorder(engine.sess_pre, "inputs_embeds")
    engine.sess_dec = Recorder(engine.sess_dec, "inputs_embeds")
    engine.sess_ac = Recorder(engine.sess_ac, "token_emb")

    sampled: list[tuple[np.ndarray, int]] = []
    sample = engine._sample

    def record(logits, *args):
        code = sample(logits, *args)
        sampled.append((np.array(logits, "<f4"), code))
        return code

    engine._sample = record

    manifest = []
    for i, case in enumerate(CASES):
        chunks, _ = normalize_to_chunks_v3_with_gaps(case["text"], max_chars=140)
        assert len(chunks) == 1, chunks
        phonemes = phonemize_text_with_emotions(chunks[0])
        voice = presets[case["voice"]]
        sampled.clear()
        inputs.clear()
        np.random.seed(i)
        wav = engine.infer(
            phonemes, ref_codes=np.asarray(voice["codes"]), speaker_emb=voice["speaker_emb"],
        )
        np.concatenate(inputs).tofile(out / f"case{i}.inputs.f32")
        np.stack([scores for scores, _ in sampled]).tofile(out / f"case{i}.logits.f32")
        wav.astype("<f4").tofile(out / f"case{i}.f32")
        ids = engine.tokenizer.encode(phonemes, add_special_tokens=False).ids
        manifest.append({
            **case, "phonemes": phonemes, "ids": ids, "wav": f"case{i}.f32",
            "codes": [code for _, code in sampled], "logits": f"case{i}.logits.f32",
            "inputs": f"case{i}.inputs.f32",
        })
        print(f"case {i}: {len(wav) / 48000:.2f} s  {phonemes}")
    (out / "cases.json").write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
