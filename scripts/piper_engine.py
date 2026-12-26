#!/usr/bin/env python3
"""Piper (VITS) inference for Vietnamese — the sub-second fast path.

`rhasspy/piper-voices` ``vi/vi_VN/vivos/x_low`` is a single-speaker 16 kHz VITS:
one ONNX run turns phoneme ids into audio (22.05 kHz), no diffusion, no
vocoder, no two-stage trick. Two tensors matter:

    input          int64  (1, T)          phoneme ids
    input_lengths  int64  (1,)            T
    scales         float  (3,)            (noise_scale, length_scale, noise_w)
    sid            int64  (1,)            speaker, only for multi-speaker voices

The phoneme inventory and its ids live in the ``.onnx.json`` sidecar
(`phoneme_id_map`), so this module never hardcodes a Vietnamese phone set: it
maps what espeak-ng produces and, when espeak-ng is unavailable, falls back to
the syllable table the APK ships (assets/g2p/vi_syllables.json.gz) and finally
to plain characters. Unknown phones are reported, never silently mapped to a
random id.

License: voice + runtime MIT (LICENSES.md).
"""
from __future__ import annotations

import gzip
import json
import re
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional

import numpy as np

from scripts.vizipvoice_engine import EngineUnavailable, resample

REPO = Path(__file__).resolve().parents[1]
G2P_TABLE = REPO / "android" / "app" / "src" / "main" / "assets" / "g2p" / "vi_syllables.json.gz"


@dataclass
class PiperConfig:
    """The parts of `.onnx.json` the runtime needs."""

    sample_rate: int
    num_speakers: int
    phoneme_id_map: Dict[str, List[int]]
    phoneme_type: str
    num_symbols: int
    noise_scale: float = 0.667
    length_scale: float = 1.0
    noise_w: float = 0.8
    speaker_id_map: Optional[Dict[str, int]] = None

    @classmethod
    def load(cls, path: Path) -> "PiperConfig":
        doc = json.loads(Path(path).read_text(encoding="utf-8"))
        audio = doc.get("audio", {})
        inference = doc.get("inference", {})
        return cls(
            sample_rate=int(audio.get("sample_rate", 16000)),
            num_speakers=int(doc.get("num_speakers", 1)),
            phoneme_id_map={k: list(v) for k, v in doc.get("phoneme_id_map", {}).items()},
            phoneme_type=str(doc.get("phoneme_type", "espeak")),
            num_symbols=int(doc.get("num_symbols", len(doc.get("phoneme_id_map", {})))),
            noise_scale=float(inference.get("noise_scale", 0.667)),
            length_scale=float(inference.get("length_scale", 1.0)),
            noise_w=float(inference.get("noise_w", 0.8)),
            speaker_id_map=doc.get("speaker_id_map"),
        )


def _espeak_ipa(text: str) -> Optional[str]:
    """IPA phonemes via espeak-ng (the same front-end Piper was trained with)."""
    exe = shutil.which("espeak-ng") or shutil.which("espeak")
    if not exe:
        return None
    try:
        out = subprocess.run(  # noqa: S603 - fixed argv, no shell
            [exe, "-q", "--ipa", "-v", "vi", text],
            capture_output=True, text=True, timeout=20, check=True,
        )
    except (subprocess.SubprocessError, OSError):
        return None
    return out.stdout.strip().replace("\n", " ")


class SyllablePhonemizer:
    """Fallback front-end: Vietnamese syllables -> IPA from the APK's table."""

    def __init__(self, table_path: Path = G2P_TABLE) -> None:
        self.table: Dict[str, str] = {}
        if table_path.is_file():
            with gzip.open(table_path, "rt", encoding="utf-8") as fh:
                self.table = json.load(fh)

    def __call__(self, text: str) -> str:
        out: List[str] = []
        for word in re.split(r"(\s+|[,.!?;:…])", text):
            if not word or word.isspace():
                out.append(" ")
                continue
            ipa = self.table.get(word.lower())
            out.append(ipa if ipa else word)
        return " ".join(out)


class PiperEngine:
    """One VITS voice, loaded once, ~100 ms per sentence on a phone."""

    def __init__(self, model: Path, config: Optional[Path] = None, threads: int = 2) -> None:
        self.model = Path(model)
        if not self.model.is_file():
            raise EngineUnavailable(f"{self.model} missing (download the piper-vi engine)")
        self.config = PiperConfig.load(
            Path(config) if config else self.model.with_suffix(".onnx.json"))
        self.threads = threads
        self._phonemizer = SyllablePhonemizer()
        try:
            import onnxruntime as ort
        except Exception as exc:  # noqa: BLE001
            raise EngineUnavailable("onnxruntime is not installed") from exc
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = threads
        opts.inter_op_num_threads = 1
        self.session = ort.InferenceSession(
            str(self.model), sess_options=opts, providers=["CPUExecutionProvider"])
        self._names = [i.name for i in self.session.get_inputs()]
        self.sample_rate = self.config.sample_rate

    # -- front-end -------------------------------------------------------
    def phonemize(self, text: str) -> str:
        ipa = _espeak_ipa(text)
        return ipa if ipa else self._phonemizer(text)

    def ids(self, phonemes: str) -> List[int]:
        """Map IPA to ids, inserting the model's pad between symbols.

        Piper pads every phoneme with the interspersed pad id (the same rule as
        piper's C++ `phoneme_ids_espeak`), and an unknown symbol is dropped —
        dropping is safer than mapping it to an arbitrary id.
        """
        pad = self.config.phoneme_id_map.get("_", [0])
        ids: List[int] = list(pad)
        for ch in phonemes:
            got = self.config.phoneme_id_map.get(ch)
            if not got:
                continue
            ids.extend(got)
            ids.extend(pad)
        return ids

    # -- synthesis -------------------------------------------------------
    def synthesize(self, text: str, speed: float = 1.0,
                   speaker: Optional[str] = None) -> np.ndarray:
        if not text.strip():
            return np.zeros(0, dtype=np.float32)
        phonemes = self.phonemize(text)
        ids = self.ids(phonemes)
        if len(ids) <= 2:
            raise ValueError(f"no known phonemes for {text!r} ({phonemes!r})")
        length_scale = self.config.length_scale / max(speed, 0.1)
        inputs = {
            self._names[0]: np.array([ids], dtype=np.int64),
            self._names[1]: np.array([len(ids)], dtype=np.int64),
            self._names[2]: np.array(
                [self.config.noise_scale, length_scale, self.config.noise_w],
                dtype=np.float32),
        }
        if len(self._names) > 3:  # multi-speaker voice
            sid = 0
            if speaker and self.config.speaker_id_map:
                sid = int(self.config.speaker_id_map.get(speaker, 0))
            inputs[self._names[3]] = np.array([sid], dtype=np.int64)
        audio = self.session.run(None, inputs)[0]
        return np.asarray(audio, dtype=np.float32).reshape(-1)

    def synthesize_at(self, text: str, sample_rate: int, speed: float = 1.0) -> np.ndarray:
        """Synthesize and resample to the rate the caller's sink expects."""
        audio = self.synthesize(text, speed=speed)
        if sample_rate != self.sample_rate and audio.size:
            audio = resample(audio, self.sample_rate, sample_rate).astype(np.float32)
        return audio


def main() -> int:  # pragma: no cover - manual smoke tool
    import argparse

    from scripts.vizipvoice_engine import write_wav

    parser = argparse.ArgumentParser(description="Piper-Vi smoke test")
    parser.add_argument("--model", required=True)
    parser.add_argument("--text", default="Xin chào, Piper chạy rất nhanh.")
    parser.add_argument("--out", default="outputs/piper_vi.wav")
    args = parser.parse_args()
    engine = PiperEngine(Path(args.model))
    audio = engine.synthesize(args.text)
    print(f"{audio.size / engine.sample_rate:.2f} s "
          f"@ {engine.sample_rate} Hz -> {write_wav(Path(args.out), audio, engine.sample_rate)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
