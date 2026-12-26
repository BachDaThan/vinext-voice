#!/usr/bin/env python3
"""A ViZipVoice reference clip: the audio *and* what it says.

ZipVoice is zero-shot: a "voice" is a 3-8 s prompt plus its transcript, not a
speaker embedding. That is why a clip is validated here — a prompt that is too
short, silent, clipped or longer than the window is the most reliable way to make
the engine produce garbage — and why the transcript sits beside the audio.
"""
from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

import numpy as np

from scripts.vizipvoice_features import SAMPLE_RATE, resample

MIN_SECONDS = 3.0
MAX_SECONDS = 8.0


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
