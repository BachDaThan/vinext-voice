#!/usr/bin/env python3
"""Signal front-end of ViZipVoice: log-mel, STFT/ISTFT and edge trimming.

The flow-matching decoder does not produce audio — it produces 100-bin log-mel
features, so the same filterbank that encodes the reference clip (the prompt)
decodes the output. Everything here mirrors the reference pipeline
(k2-fsa/sherpa-onnx `scripts/zipvoice/zh-en/test_onnx.py`):

    n_fft 1024, hop 256, hann window, centre padding,
    fmin 0, fmax 12000, mel = 2595*log10(1 + f/700), no slaney norm,
    log(mel + 1e-10) * 0.1.

Kept in its own module so the arithmetic can be tested on a laptop without any
ONNX Runtime session (`tests/test_synth_engines.py`).
"""
from __future__ import annotations

from typing import Tuple

import numpy as np

SAMPLE_RATE = 24_000
N_FFT = 1024
HOP = 256
MEL_BINS = 100
FEAT_SCALE = 0.1
FMIN = 0.0
FMAX = SAMPLE_RATE / 2.0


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
