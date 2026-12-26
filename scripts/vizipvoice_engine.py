#!/usr/bin/env python3
"""ViZipVoice on ONNX Runtime — the Vietnamese quality engine (Apache-2.0).

Three graphs, exactly the reference pipeline:

    text_encoder.int8.onnx  (tokens, prompt_tokens, prompt_features_len, speed)
        -> text_condition (1, T, 100)
    fm_decoder.int8.onnx    (t, x, text_condition, speech_condition, guidance)
        -> velocity; x += v*dt over t_shift-warped Euler steps (4-8)
    vocos_24khz.onnx        (1, 100, T) -> (mag, cos, sin) -> ISTFT -> 24 kHz

Non-autoregressive: the cost is the step count, not the sentence length. That is
what replaced the old engine's 16-22 s per sentence on a Snapdragon 730.

The DSP front-end lives in `scripts/vizipvoice_features.py` and the reference
clip type in `scripts/voice_preset.py`; both are re-exported here so callers keep
one import (`from scripts.vizipvoice_engine import VoicePreset, log_mel`).
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

from scripts.vizipvoice_features import (  # noqa: F401  (re-exported)
    FEAT_SCALE,
    HOP,
    MEL_BINS,
    N_FFT,
    SAMPLE_RATE,
    istft,
    log_mel,
    mel_filterbank,
    resample,
    stft_mag,
    trim_silence,
    write_wav,
)
from scripts.voice_preset import MAX_SECONDS, MIN_SECONDS, VoicePreset  # noqa: F401

REPO = Path(__file__).resolve().parents[1]


class EngineUnavailable(RuntimeError):
    """Weights or onnxruntime are missing; the caller falls back to Piper-Vi."""


class CharTokenizer:
    """`tokens.txt` of ViZipvoice: one character per line plus an id."""

    def __init__(self, table: Dict[str, int]) -> None:
        self.table = table

    @classmethod
    def from_file(cls, path: Path) -> "CharTokenizer":
        table: Dict[str, int] = {}
        for line in Path(path).read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line:
                continue
            fields = line.split()
            if len(fields) == 1:
                table[" "] = int(fields[0])
            else:
                table[fields[0]] = int(fields[1])
        if not table:
            raise EngineUnavailable(f"{path}: empty token table")
        return cls(table)

    def encode(self, text: str) -> List[int]:
        return [self.table[ch] for ch in text if ch in self.table]

    def __len__(self) -> int:
        return len(self.table)


# ---------------------------------------------------------------------- engine

class ViZipVoiceEngine:
    """text_encoder + fm_decoder + vocos, all through onnxruntime."""

    def __init__(self, model_dir: Path, threads: int = 2, steps: int = 8,
                 guidance: float = 1.0, t_shift: float = 0.5) -> None:
        self.dir = Path(model_dir)
        self.threads = threads
        self.steps = max(1, min(16, steps))
        self.guidance = guidance
        self.t_shift = t_shift
        self.bank = mel_filterbank()
        self.tokenizer = self._load_tokenizer()
        self._ort, self._encoder, self._decoder, self._vocoder = self._load_sessions()
        self.feat_dim = MEL_BINS

    # -- loading ---------------------------------------------------------
    def _load_tokenizer(self) -> CharTokenizer:
        path = self.dir / "tokens.txt"
        if not path.is_file():
            raise EngineUnavailable(f"{path} missing (download the vizipvoice engine)")
        return CharTokenizer.from_file(path)

    def _load_sessions(self):
        try:
            import onnxruntime as ort
        except Exception as exc:  # noqa: BLE001 - any import failure is "absent"
            raise EngineUnavailable("onnxruntime is not installed") from exc
        need = {
            "text_encoder": self.dir / "text_encoder.int8.onnx",
            "fm_decoder": self.dir / "fm_decoder.int8.onnx",
            "vocoder": self.dir / "vocos_24khz.onnx",
        }
        missing = [str(p) for p in need.values() if not p.is_file()]
        if missing:
            raise EngineUnavailable("missing weights: " + ", ".join(missing))
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = self.threads
        opts.inter_op_num_threads = 1
        sessions = {
            key: ort.InferenceSession(str(path), sess_options=opts,
                                      providers=["CPUExecutionProvider"])
            for key, path in need.items()
        }
        return ort, sessions["text_encoder"], sessions["fm_decoder"], sessions["vocoder"]

    # -- metadata --------------------------------------------------------
    def meta(self) -> Dict[str, object]:
        doc = {}
        for name in ("model.json", "config.json"):
            path = self.dir / name
            if path.is_file():
                try:
                    doc[name] = json.loads(path.read_text(encoding="utf-8"))
                except json.JSONDecodeError:
                    pass
        return doc

    def timestamps(self) -> np.ndarray:
        """The Euler grid of the flow matcher (`t_shift` warps it toward t=0)."""
        steps = np.linspace(0.0, 1.0, self.steps + 1)
        if self.t_shift != 1.0:
            steps = self.t_shift * steps / (1.0 + (self.t_shift - 1.0) * steps)
        return steps

    # -- synthesis -------------------------------------------------------
    def synthesize(self, text: str, prompt: VoicePreset, seed: int = 0,
                   speed: float = 1.0) -> np.ndarray:
        if not text.strip():
            return np.zeros(0, dtype=np.float32)
        prompt_features = log_mel(prompt.wav, prompt.sr, self.bank)
        prompt_ids = self.tokenizer.encode(prompt.transcript)
        if not prompt_ids:
            raise ValueError("prompt transcript produced no tokens")
        ids = self.tokenizer.encode(text)
        if not ids:
            raise ValueError(f"text produced no tokens: {text!r}")

        text_condition = self._run_encoder(ids, prompt_ids,
                                          prompt_features.shape[0], speed)
        frames = text_condition.shape[1]
        rng = np.random.default_rng(seed)
        x = rng.standard_normal((1, frames, self.feat_dim)).astype(np.float32)

        speech = np.zeros((1, frames, self.feat_dim), dtype=np.float32)
        kept = min(prompt_features.shape[0], frames)
        speech[0, :kept] = prompt_features[:kept]

        steps = self.timestamps()
        for i in range(self.steps):
            velocity = self._run_decoder(float(steps[i]), x, text_condition, speech)
            x = x + velocity * float(steps[i + 1] - steps[i])

        x = x[:, prompt_features.shape[0]:, :]
        if x.shape[1] == 0:
            raise ValueError("text is too short for the prompt length")
        mel = (x[0] / FEAT_SCALE).T  # (100, T)
        return self._vocode(mel)

    def _run_encoder(self, ids: Sequence[int], prompt_ids: Sequence[int],
                     prompt_len: int, speed: float) -> np.ndarray:
        session = self._encoder
        inputs = {
            session.get_inputs()[0].name: np.array([list(ids)], dtype=np.int64),
            session.get_inputs()[1].name: np.array([list(prompt_ids)], dtype=np.int64),
            session.get_inputs()[2].name: np.array(int(prompt_len), dtype=np.int64),
            session.get_inputs()[3].name: np.array(float(speed), dtype=np.float32),
        }
        return np.asarray(session.run(None, inputs)[0], dtype=np.float32)

    def _run_decoder(self, t: float, x: np.ndarray, text_condition: np.ndarray,
                     speech_condition: np.ndarray) -> np.ndarray:
        session = self._decoder
        inputs = {
            session.get_inputs()[0].name: np.array(t, dtype=np.float32),
            session.get_inputs()[1].name: x,
            session.get_inputs()[2].name: text_condition,
            session.get_inputs()[3].name: speech_condition,
            session.get_inputs()[4].name: np.array(self.guidance, dtype=np.float32),
        }
        return np.asarray(session.run(None, inputs)[0], dtype=np.float32)

    def _vocode(self, mel: np.ndarray) -> np.ndarray:
        session = self._vocoder
        batch = mel[None].astype(np.float32)  # (1, 100, T)
        mag, cos, sin = session.run(None, {session.get_inputs()[0].name: batch})[:3]
        spec = (mag * (cos + 1j * sin))[0].T  # (frames, n_fft/2+1)
        audio = istft(spec)
        return trim_silence(np.clip(audio, -1.0, 1.0).astype(np.float32))


def trim_silence(x: np.ndarray, frame: int = 2048, hop: int = 512,
                 threshold: float = 0.5) -> np.ndarray:
    """Drop the model's lead-in silence (same rule as the reference script)."""
    if x.size <= frame:
        return x
    energies = [float(np.sum(np.abs(x[i:i + frame]) ** 2))
                for i in range(0, x.size - frame, hop)]
    first = next((i for i, e in enumerate(energies) if e > threshold), 0)
    start = max(first - 3, 0) * hop
    return x[start:]


def write_wav(path: Path, audio: np.ndarray, sr: int = SAMPLE_RATE) -> Path:
    """16-bit mono WAV, peak-safe (never clips, never NaN)."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    x = np.nan_to_num(np.asarray(audio, dtype=np.float64), nan=0.0, posinf=0.0, neginf=0.0)
    peak = float(np.max(np.abs(x))) if x.size else 0.0
    if peak > 0.999:
        x = x / peak * 0.891
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes((np.clip(x, -1.0, 1.0) * 32767).astype("<i2").tobytes())
    return path


def main() -> int:  # pragma: no cover - manual smoke tool
    import argparse

    parser = argparse.ArgumentParser(description="ViZipVoice front-end self-check")
    parser.add_argument("--model-dir", required=True)
    parser.add_argument("--text", default="Xin chào, đây là ViZipVoice.")
    parser.add_argument("--prompt-wav", default=None)
    parser.add_argument("--prompt-text", default="")
    parser.add_argument("--out", default="outputs/vizipvoice.wav")
    parser.add_argument("--steps", type=int, default=8)
    args = parser.parse_args()
    engine = ViZipVoiceEngine(Path(args.model_dir), steps=args.steps)
    preset = (VoicePreset.from_wav("prompt", Path(args.prompt_wav), args.prompt_text)
              if args.prompt_wav else engine_default_prompt(engine))
    audio = engine.synthesize(args.text, preset)
    print(f"wrote {write_wav(Path(args.out), audio)} ({audio.size / SAMPLE_RATE:.2f} s)")
    return 0


def engine_default_prompt(engine: ViZipVoiceEngine) -> VoicePreset:
    """First `voices/*.wav` of the model package (the 30 shipped presets)."""
    voices = sorted((engine.dir / "voices").glob("*.wav"))
    if not voices:
        raise EngineUnavailable(f"no reference voices under {engine.dir / 'voices'}")
    return VoicePreset.from_wav(voices[0].stem, voices[0])


if __name__ == "__main__":
    sys.exit(main())
