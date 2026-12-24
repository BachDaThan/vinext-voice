#!/usr/bin/env python3
"""Prosody & emotion DSP for vinext-voice (numpy + scipy + soxr only).

Everything here operates on raw float arrays so it can sit between any
engine's `infer()` output and the .wav writer:

    pitch     change_pitch()   — resample + WSOLA, duration preserved
    speed     change_speed()   — WSOLA time-stretch, pitch preserved
    formants  brightness()     — RBJ high-shelf biquad (âm sắc "sáng/tối")
    space     reverb()         — Schroeder 4-comb + 2-allpass
    radio     radio()          — bandpass 300–3400 Hz + soft saturation
    emotion   apply_preset()   — normal / cute / sad / warm from ONE voice
    rhythm    insert_pauses() + render_passages() — cinematic pauses by
              punctuation (rhythm_delay from vi_text.py) between sentences

Approaches compared (docs/VOICE_FX.md §approaches):
  A. DSP-only transforms on the engine output (chosen — no extra model, no
     extra license, runs on-device too);
  B. Qwen3-TTS VoiceDesign text-prompt re-synthesis (Apache-2.0) — documented
     workflow for generating NEW emotion samples, not required at runtime;
  C. per-emotion fine-tuned models — rejected: needs training data/weights.

All functions are pure (no globals, no file IO), preallocate their output,
and are covered by tests/test_edge_suite.py + tests/test_voice_fx.py.
"""
from __future__ import annotations

import sys
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence

import numpy as np
from scipy import signal

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts.vi_text import rhythm_delays  # noqa: E402

# Emotion presets — one base voice -> many samples (approach A).
# pitch_st: semitones, speed: ratio, brightness_db: high-shelf gain,
# reverb_mix: wet amount 0..1.
EMOTION_PRESETS: Dict[str, Dict[str, float]] = {
    "normal": {"pitch_st": 0.0, "speed": 1.0, "brightness_db": 0.0, "reverb_mix": 0.0},
    "cute": {"pitch_st": 2.2, "speed": 1.06, "brightness_db": 2.0, "reverb_mix": 0.08},
    "sad": {"pitch_st": -2.0, "speed": 0.94, "brightness_db": -2.5, "reverb_mix": 0.18},
    "warm": {"pitch_st": -1.0, "speed": 0.97, "brightness_db": -1.0, "reverb_mix": 0.12},
}


# ----------------------------------------------------------------- primitives

def change_speed(x: np.ndarray, sr: int, ratio: float,
                 frame_ms: float = 45.0, search_ms: float = 12.0) -> np.ndarray:
    """WSOLA time-stretch: duration /= ratio, pitch unchanged.

    Overlap-add with a Hanning window; each synthesis frame picks the
    analysis frame (within ±search_ms of the nominal position) whose
    correlation with the already-written output is largest, so phase
    discontinuities (the classic "metallic" artifact) stay below the
    correlation threshold instead of being audible.
    """
    x = np.asarray(x, dtype=np.float64)
    n = x.shape[0]
    if ratio <= 0:
        raise ValueError("ratio must be > 0")
    if abs(ratio - 1.0) < 1e-3 or n == 0:
        return x.copy()
    frame = max(16, int(sr * frame_ms / 1000.0))
    search = max(0, int(sr * search_ms / 1000.0))
    if n <= frame * 2:
        # too short for WSOLA: linear resample fallback (still correct pitch)
        target = max(1, int(round(n / ratio)))
        return np.interp(np.linspace(0.0, n - 1, target), np.arange(n), x)

    hop_a = frame // 2
    hop_s = max(1, int(round(hop_a / ratio)))
    n_frames = (n - frame - search) // hop_a + 1
    if n_frames < 2:
        target = max(1, int(round(n / ratio)))
        return np.interp(np.linspace(0.0, n - 1, target), np.arange(n), x)

    out_len = n_frames * hop_s + frame
    out = np.zeros(out_len, dtype=np.float64)
    norm = np.zeros(out_len, dtype=np.float64)
    win = np.hanning(frame)

    pos_a = 0
    max_candidates = 64  # coarse grid — bounded work per frame (no hot-loop blowup)
    for k in range(n_frames):
        pos_s = k * hop_s
        lo = max(0, pos_a - search)
        hi = min(n - frame, pos_a + search)  # cand + frame <= n
        if hi < lo:
            lo = hi = min(max(pos_a, 0), n - frame)
        if hi > lo and pos_s > 0:
            ref = out[pos_s:pos_s + frame]
            step = max(1, (hi - lo) // max_candidates)
            best, best_score = pos_a, -np.inf
            for cand in range(lo, hi + 1, step):
                seg = x[cand:cand + frame]
                score = float(np.dot(seg, ref))
                if score > best_score:
                    best_score, best = score, cand
            pos_a = best
        pos_a = min(max(pos_a, 0), n - frame)  # always a full frame
        seg = x[pos_a:pos_a + frame] * win
        out[pos_s:pos_s + frame] += seg
        norm[pos_s:pos_s + frame] += win
        pos_a += hop_a

    tail = n_frames * hop_s + frame
    nz = norm[:tail] > 1e-8
    out[:tail][nz] /= norm[:tail][nz]
    result = out[:tail]
    target = max(1, int(round(n / ratio)))
    if result.shape[0] < target:
        result = np.pad(result, (0, target - result.shape[0]))
    return result[:target]


def change_pitch(x: np.ndarray, sr: int, semitones: float) -> np.ndarray:
    """Pitch shift by `semitones` with duration preserved.

    Classic two-step: resample (pitch AND duration move together) then
    WSOLA-stretch back to the original length. soxr VHQ does the resample.
    """
    if abs(semitones) < 1e-3:
        return np.asarray(x, dtype=np.float64).copy()
    import soxr

    ratio = 2.0 ** (semitones / 12.0)
    xf = np.asarray(x, dtype=np.float64)
    # Pretend the input was recorded at sr*ratio -> playback at sr raises pitch.
    y = soxr.resample(xf, sr * ratio, sr, quality="VHQ")
    # Restore duration: stretch by 1/ratio (change_speed divides by its ratio).
    y = change_speed(y, sr, 1.0 / ratio)
    n = xf.shape[0]
    if y.shape[0] < n:
        y = np.pad(y, (0, n - y.shape[0]))
    return y[:n]


def _high_shelf_coeffs(sr: int, freq: float, gain_db: float):
    """RBJ audio-EQ-cookbook high-shelf (S=1) — biquad coefficients."""
    a = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * np.pi * freq / sr
    cos_w = np.cos(w0)
    sin_w = np.sin(w0)
    alpha = sin_w / 2.0 * np.sqrt(2.0)
    sqrt_a2 = 2.0 * np.sqrt(a) * alpha
    b0 = a * ((a + 1.0) + (a - 1.0) * cos_w + sqrt_a2)
    b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w)
    b2 = a * ((a + 1.0) + (a - 1.0) * cos_w - sqrt_a2)
    a0 = (a + 1.0) - (a - 1.0) * cos_w + sqrt_a2
    a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cos_w)
    a2 = (a + 1.0) - (a - 1.0) * cos_w - sqrt_a2
    return np.array([b0, b1, b2]) / a0, np.array([1.0, a1 / a0, a2 / a0])


def brightness(x: np.ndarray, sr: int, gain_db: float, freq: float = 3000.0) -> np.ndarray:
    """Formant-area tilt: high-shelf at `freq` with `gain_db` (+ = sáng)."""
    if abs(gain_db) < 0.05:
        return np.asarray(x, dtype=np.float64).copy()
    b, a = _high_shelf_coeffs(sr, freq, gain_db)
    return signal.lfilter(b, a, np.asarray(x, dtype=np.float64))


def _comb(x: np.ndarray, sr: int, delay_ms: float, t60_s: float) -> np.ndarray:
    d = max(1, int(sr * delay_ms / 1000.0))
    g = 10.0 ** (-3.0 * (d / sr) / max(0.05, t60_s))
    a = np.zeros(d + 1)
    a[0] = 1.0
    a[d] = -g
    return signal.lfilter([1.0], a, x)


def _allpass(x: np.ndarray, sr: int, delay_ms: float, g: float = 0.7) -> np.ndarray:
    d = max(1, int(sr * delay_ms / 1000.0))
    b = np.zeros(d + 1)
    b[0] = -g
    b[d] = 1.0
    a = np.zeros(d + 1)
    a[0] = 1.0
    a[d] = -g
    return signal.lfilter(b, a, x)


def reverb(x: np.ndarray, sr: int, mix: float = 0.15, decay_s: float = 1.1) -> np.ndarray:
    """Schroeder reverb: 4 parallel combs -> 2 series allpasses -> wet/dry.

    Allocates the tail buffers once (lfilter) — no per-sample Python loop.
    """
    if mix <= 0.0:
        return np.asarray(x, dtype=np.float64).copy()
    xf = np.asarray(x, dtype=np.float64)
    wet = np.zeros_like(xf)
    for delay_ms in (29.7, 37.1, 41.1, 43.7):
        wet += _comb(xf, sr, delay_ms, decay_s)
    wet /= 4.0
    wet = _allpass(wet, sr, 5.0)
    wet = _allpass(wet, sr, 1.7)
    return (1.0 - mix) * xf + mix * wet


def radio(x: np.ndarray, sr: int) -> np.ndarray:
    """Radio/lo-fi: 300–3400 Hz bandpass + tanh soft saturation + level."""
    xf = np.asarray(x, dtype=np.float64)
    sos = signal.butter(4, [300.0, 3400.0], btype="bandpass", fs=sr, output="sos")
    y = signal.sosfilt(sos, xf)
    y = np.tanh(y * 1.8) / np.tanh(1.8)
    peak = np.max(np.abs(y)) or 1.0
    return y / peak * 0.89


# ------------------------------------------------------------------ emotion

def apply_preset(x: np.ndarray, sr: int, preset: str) -> np.ndarray:
    """Apply a named emotion preset (EMOTION_PRESETS) in a fixed order:
    pitch -> speed -> brightness -> reverb. Unknown preset = ValueError."""
    if preset not in EMOTION_PRESETS:
        raise ValueError(
            f"unknown preset {preset!r}; choose from {sorted(EMOTION_PRESETS)}",
        )
    p = EMOTION_PRESETS[preset]
    y = np.asarray(x, dtype=np.float64)
    if p["pitch_st"]:
        y = change_pitch(y, sr, p["pitch_st"])
    if p["speed"] != 1.0:
        y = change_speed(y, sr, p["speed"])
    if p["brightness_db"]:
        y = brightness(y, sr, p["brightness_db"])
    if p["reverb_mix"]:
        y = reverb(y, sr, p["reverb_mix"])
    return y


# ------------------------------------------------------------- DSP seeds
# Voice-pack seeds (gen_packs.py) are clamped to these hard limits before
# any DSP runs: "extreme" pack presets (Quai vat / Lao to / He thong) sit
# at the edges of these ranges and must still render click-free (disaster
# 3 -> tests/test_voice_packs.py sweeps every shipped seed).
SAFE_DSP_LIMITS: Dict[str, tuple] = {
    "pitch_st": (-6.0, 6.0),
    "speed": (0.80, 1.25),
    "brightness_db": (-6.0, 6.0),
    "reverb_mix": (0.0, 0.45),
}

_IDENTITY_SEED = {
    "pitch_st": 0.0, "speed": 1.0, "brightness_db": 0.0,
    "reverb_mix": 0.0, "radio": False,
}


def clamp_seed(seed: Dict[str, object]) -> Dict[str, object]:
    """Clamp a pack seed into SAFE_DSP_LIMITS; unknown keys raise (no silent
    ignore — a typo'd param must never slip through un-applied)."""
    unknown = set(seed) - set(_IDENTITY_SEED)
    if unknown:
        raise ValueError(f"unknown dsp seed keys: {sorted(unknown)}")
    out = dict(_IDENTITY_SEED)
    for key, (lo, hi) in SAFE_DSP_LIMITS.items():
        if key in seed and seed[key] is not None:
            try:
                val = float(seed[key])  # type: ignore[arg-type]
            except (TypeError, ValueError) as exc:
                raise ValueError(f"dsp seed {key!r} not numeric: {seed[key]!r}") from exc
            if not np.isfinite(val):  # min/max would let NaN through
                raise ValueError(f"dsp seed {key!r} not finite: {seed[key]!r}")
            out[key] = min(max(val, lo), hi)
    if "radio" in seed and seed["radio"] is not None:
        out["radio"] = bool(seed["radio"])
    return out


def apply_dsp_seed(x: np.ndarray, sr: int, seed: Dict[str, object]) -> np.ndarray:
    """Apply one voice-pack DSP seed: pitch -> speed -> brightness ->
    reverb -> (optional) radio, same order as apply_preset.

    Identity seeds return an untouched copy (no processing, no level
    change). When DSP DID run and the peak reaches full scale, a safety
    ceiling of -1 dBFS (0.891) is applied — output-side protection only,
    never part of the identity path.
    """
    s = clamp_seed(seed)
    # One NaN sample would spread through the filters over all that follows.
    y = np.nan_to_num(np.asarray(x, dtype=np.float64), nan=0.0, posinf=0.0, neginf=0.0)
    if s == _IDENTITY_SEED or not y.size:
        return y
    if s["pitch_st"]:
        y = change_pitch(y, sr, float(s["pitch_st"]))
    if s["speed"] != 1.0:
        y = change_speed(y, sr, float(s["speed"]))
    if s["brightness_db"]:
        y = brightness(y, sr, float(s["brightness_db"]))
    if s["reverb_mix"]:
        y = reverb(y, sr, float(s["reverb_mix"]))
    if s["radio"]:
        return radio(y, sr)  # radio() already caps at 0.89 peak
    peak = float(np.max(np.abs(y))) if y.size else 0.0
    if peak >= 0.999:
        y = y / peak * 0.891
    return y


# ------------------------------------------------------------------- rhythm

def insert_pauses(segments: Sequence[np.ndarray], sr: int,
                  delays: Sequence[float]) -> np.ndarray:
    """Concatenate audio segments with `delays` seconds of silence between
    them (cinetic rhythm). Preallocates the exact output length once."""
    if not segments:
        return np.zeros(0, dtype=np.float64)
    if len(delays) != len(segments):
        raise ValueError("delays must match segments 1:1")
    silence = [np.zeros(int(round(d * sr))) for d in delays]
    total = sum(s.shape[0] for s in segments) + sum(s.shape[0] for s in silence)
    out = np.empty(total, dtype=np.float64)
    pos = 0
    for i, seg in enumerate(segments):
        s = np.asarray(seg, dtype=np.float64)
        out[pos:pos + s.shape[0]] = s
        pos += s.shape[0]
        if i < len(silence):
            z = silence[i]
            out[pos:pos + z.shape[0]] = z
            pos += z.shape[0]
    return out[:pos]


def render_passages(
    sentences: Sequence[str],
    synth_fn: Callable[[str], np.ndarray],
    sr: int,
    preset: str = "normal",
) -> np.ndarray:
    """Cinetic pipeline: synth each sentence -> punctuation-driven pause ->
    concat -> emotion preset. `synth_fn` is injected (engines are optional
    at import time), so the whole rhythm path is testable offline."""
    if not sentences:
        return np.zeros(0, dtype=np.float64)
    segments = [np.asarray(synth_fn(s), dtype=np.float64) for s in sentences]
    delays = rhythm_delays(sentences)
    audio = insert_pauses(segments, sr, delays)
    return apply_preset(audio, sr, preset)


def list_presets() -> List[str]:
    return sorted(EMOTION_PRESETS)


if __name__ == "__main__":
    # Self-demo: 1 s tone through every preset, writes outputs/voice_fx_demo.
    sr = 24000
    t = np.arange(sr) / sr
    demo = 0.4 * np.sin(2 * np.pi * 220 * t) + 0.2 * np.sin(2 * np.pi * 440 * t)
    out_dir = REPO / "outputs"
    out_dir.mkdir(exist_ok=True)
    from scipy.io import wavfile

    for name in list_presets():
        y = apply_preset(demo, sr, name)
        wavfile.write(out_dir / f"voice_fx_{name}.wav", sr,
                      (np.clip(y, -1, 1) * 32767).astype(np.int16))
        print(f"{name}: {y.shape[0]} samples")
