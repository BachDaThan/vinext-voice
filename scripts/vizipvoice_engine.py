#!/usr/bin/env python3
"""ViZipVoice (ZipVoice NAR) inference in pure NumPy + onnxruntime.

The pipeline is exactly the reference one (k2-fsa/sherpa-onnx
``scripts/zipvoice/zh-en/test_onnx.py``, mirrored by ViZipvoice's Gradio app),
only rearranged so it can run on a phone or a Kaggle CPU:

    text  -> tokens (tokens.txt, char level)
    prompt wav (3–8 s) -> 100-bin log-mel (n_fft 1024, hop 256, hann, centre)
    text_encoder(tokens, prompt_tokens, prompt_len, speed) -> text_condition
    x ~ N(0, 1) of the same shape as text_condition
    repeat 4–8 Euler steps:  x += fm_decoder(t, x, text_cond, speech_cond, g) * dt
    drop the prompt frames, x *= 10, transpose -> mel (1, 100, T)
    vocos_24khz.onnx(mel) -> (mag, cos, sin) -> complex STFT -> ISTFT -> 24 kHz

Why it is fast (the whole point of this engine)
---------------------------------------------
ZipVoice is Non-Autoregressive: a fixed number of grid steps (4–8 here) replace
the token-by-token loop of the old ``vieneu-turbo`` engine. On a Snapdragon 730
that is the difference between ~16 s and well under a second per sentence.

Zero-shot cloning
-----------------
Any 3–8 s clip plus its transcript becomes ``(prompt_features, prompt_tokens)``
— no fine-tuning, no extra weights. `VoicePreset.from_audio` validates the clip
(duration, sample rate, silence, clipping) before it is used, because a bad
prompt is the only way this engine produces garbage.

Everything is optional at import time: without onnxruntime or without the
weights the class raises a clear [EngineUnavailable] instead of silently
degrading.
"""
from __future__ import annotations

import json
import sys
import wave
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np

REPO = Path(__file__).resolve().parents[1]
SAMPLE_RATE = 24_000
N_FFT = 1024
HOP = 256
MEL_BINS = 100
FEAT_SCALE = 0.1
FMIN, FMAX = 0.0, SAMPLE_RATE / 2


class EngineUnavailable(RuntimeError):
    """onnxruntime or the ViZipVoice weights are missing / unusable."""


# --------------------------------------------------------------------- front-end

def mel_filterbank(sr: int = SAMPLE_RATE, n_fft: int = N_FFT,
                   bins: int = MEL_BINS, fmin: float = FMIN,
                   fmax: float = FMAX) -> np.ndarray:
    """(bins, n_fft/2+1) triangular filters, Kaldi `is_librosa` mel formula.

    Kaldi's ``is_librosa`` option selects ``mel = 2595·log10(1 + f/700)`` (the
    classic HTK curve), ``use_slaney_mel_scale=False`` keeps the triangles
    unnormalised and ``norm=""`` disables the Slaney area factor — the three
    settings the reference script passes to kaldi_native_fbank.
    """
    def hz_to_mel(f):
        return 2595.0 * np.log10(1.0 + np.asarray(f, dtype=np.float64) / 700.0)

    def mel_to_hz(m):
        return 700.0 * (10.0 ** (np.asarray(m, dtype=np.float64) / 2595.0) - 1.0)

    freqs = np.linspace(0.0, sr / 2.0, n_fft // 2 + 1)
    mels = np.linspace(hz_to_mel(fmin), hz_to_mel(fmax), bins + 2)
    hz = mel_to_hz(mels)
    bank = np.zeros((bins, freqs.size), dtype=np.float64)
    for i in range(bins):
        lo, mid, hi = hz[i], hz[i + 1], hz[i + 2]
        left = (freqs - lo) / max(mid - lo, 1e-9)
        right = (hi - freqs) / max(hi - mid, 1e-9)
        bank[i] = np.maximum(0.0, np.minimum(left, right))
    return bank


def stft_mag(x: np.ndarray, n_fft: int = N_FFT, hop: int = HOP) -> np.ndarray:
    """(frames, n_fft/2+1) magnitude of a centred, hann-windowed STFT."""
    x = np.asarray(x, dtype=np.float64)
    if x.size < n_fft:
        x = np.pad(x, (0, n_fft - x.size))
    pad = n_fft // 2
    x = np.pad(x, (pad, pad), mode="reflect" if x.size > pad else "constant")
    window = np.hanning(n_fft + 1)[:-1]
    frames = 1 + (x.size - n_fft) // hop
    idx = np.arange(n_fft)[None, :] + hop * np.arange(frames)[:, None]
    spec = np.fft.rfft(x[idx] * window[None, :], axis=1)
    return np.abs(spec).astype(np.float32)


def log_mel(wav: np.ndarray, sr: int = SAMPLE_RATE,
            bank: Optional[np.ndarray] = None) -> np.ndarray:
    """(frames, 100) log-mel features, already scaled by FEAT_SCALE."""
    if sr != SAMPLE_RATE:
        wav = resample(wav, sr, SAMPLE_RATE)
        sr = SAMPLE_RATE
    mag = stft_mag(wav)
    bank = mel_filterbank() if bank is None else bank
    mel = mag.astype(np.float64) @ bank.T
    return (np.log(mel + 1e-10) * FEAT_SCALE).astype(np.float32)


def resample(x: np.ndarray, sr_in: int, sr_out: int) -> np.ndarray:
    """Linear resampling good enough for a 3–8 s prompt (no extra dependency)."""
    x = np.asarray(x, dtype=np.float64)
    if sr_in == sr_out or x.size == 0:
        return x
    try:  # soxr is in requirements.txt for the render path
        import soxr  # type: ignore

        return np.asarray(soxr.resample(x, sr_in, sr_out), dtype=np.float64)
    except Exception:
        n = int(round(x.size * sr_out / sr_in))
        return np.interp(np.linspace(0, x.size - 1, n), np.arange(x.size), x)


def istft(spec: np.ndarray, n_fft: int = N_FFT, hop: int = HOP) -> np.ndarray:
    """Inverse of [stft_mag]'s framing, from a complex (frames, bins) spectrum."""
    spec = np.asarray(spec)
    window = np.hanning(n_fft + 1)[:-1]
    frames = spec.shape[0]
    length = hop * (frames - 1) + n_fft
    out = np.zeros(length, dtype=np.float64)
    norm = np.zeros(length, dtype=np.float64)
    time = np.fft.irfft(spec, n=n_fft, axis=1) * window[None, :]
    for i in range(frames):
        start = i * hop
        out[start:start + n_fft] += time[i]
        norm[start:start + n_fft] += window ** 2
    nz = norm > 1e-8
    out[nz] /= norm[nz]
    pad = n_fft // 2
    return out[pad:length - pad]


# ------------------------------------------------------------------- tokenizer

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


# ---------------------------------------------------------------------- preset

@dataclass
class VoicePreset:
    """A zero-shot prompt: 3–8 s of audio plus what it says."""

    name: str
    wav: np.ndarray             # mono float32 at 24 kHz
    sr: int
    transcript: str

    @property
    def seconds(self) -> float:
        return float(self.wav.size) / float(self.sr or 1)

    @classmethod
    def from_audio(cls, name: str, wav: np.ndarray, sr: int, transcript: str,
                   min_seconds: float = 3.0, max_seconds: float = 8.0) -> "VoicePreset":
        x = np.asarray(wav, dtype=np.float64).reshape(-1)
        if sr <= 0:
            raise ValueError("sample rate must be positive")
        x = resample(x, sr, SAMPLE_RATE)
        seconds = x.size / SAMPLE_RATE
        # A prompt outside the window is the only reliable way to get garbage
        # out of ZipVoice, so it is rejected here instead of at synthesis time.
        if seconds < min_seconds * 0.95:
            raise ValueError(f"prompt {name!r} is {seconds:.1f} s, need >= {min_seconds} s")
        if seconds > max_seconds * 1.05:
            raise ValueError(f"prompt {name!r} is {seconds:.1f} s, need <= {max_seconds} s")
        peak = float(np.max(np.abs(x))) if x.size else 0.0
        if peak <= 1e-4:
            raise ValueError(f"prompt {name!r} is silent")
        rms = float(np.sqrt(np.mean(x ** 2)))
        # The reference pipeline normalises the prompt to RMS 0.1 before the
        # mel front-end; doing it here keeps Android and Python identical.
        if rms < 0.1:
            x = x * (0.1 / rms)
        elif peak > 1.0:
            x = x / peak
        return cls(name=name, wav=x.astype(np.float32), sr=SAMPLE_RATE, transcript=transcript)

    @classmethod
    def from_wav(cls, name: str, path: Path, transcript: Optional[str] = None) -> "VoicePreset":
        path = Path(path)
        with wave.open(str(path), "rb") as wf:
            sr = wf.getframerate()
            channels = wf.getnchannels()
            width = wf.getsampwidth()
            raw = wf.readframes(wf.getnframes())
        if width != 2:
            raise ValueError(f"{path}: need 16-bit PCM, got {width * 8}-bit")
        data = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
        if channels > 1:
            data = data.reshape(-1, channels).mean(axis=1)
        if transcript is None:
            sidecar = path.with_suffix(".txt")
            transcript = sidecar.read_text(encoding="utf-8").strip() if sidecar.is_file() else ""
        if not transcript:
            raise ValueError(f"{path}: a transcript (.txt sidecar) is required for cloning")
        return cls.from_audio(name, data, sr, transcript)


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
