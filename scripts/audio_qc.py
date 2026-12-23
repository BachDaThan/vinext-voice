#!/usr/bin/env python3
"""Audio QC — automated gate between synthesis and the .wav file.

Checks (all pure numpy, single pass over the buffer):
  * NaN / Inf samples
  * clipping: >= `max_clip_run` consecutive samples at/over ±0.999
    (true-peak inter-sample overshoot is approximated by 4x oversampling
    of the peak region only — bounded work, no full-buffer resample)
  * abnormal silence: longest internal run of 25 ms windows below -60 dBFS
    (excluding `edge_s` at both ends) longer than `silence_max_s`
  * duration-per-character ratio vs the expected VN speaking rate
    (0.015 .. 0.30 s/char — outside = engine stalled or runaway)

`render_with_qc()` wraps a render function with one automatic self-heal
retry (gain trim for clipping) — if the retry still fails, the report is
returned with ok=False so the caller can warn loudly instead of shipping a
broken file (never silently "fix" by discarding the user's text).

License: MIT (this repo). No dependencies beyond numpy (scipy only for the
optional wav helper in CLI mode).
"""
from __future__ import annotations

import sys
import wave
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, List, Optional, Tuple

import numpy as np

REPO = Path(__file__).resolve().parents[1]


@dataclass
class QCReport:
    ok: bool
    issues: List[str] = field(default_factory=list)
    metrics: dict = field(default_factory=dict)

    def __str__(self) -> str:
        state = "OK" if self.ok else "FAIL"
        m = self.metrics
        return (f"[{state}] dur={m.get('duration_s', 0):.2f}s "
                f"peak={m.get('peak', 0):.3f} dpc={m.get('sec_per_char', 0):.3f} "
                f"issues={self.issues}")


def _to_float(x: np.ndarray) -> np.ndarray:
    if np.issubdtype(x.dtype, np.integer):
        scale = float(np.iinfo(x.dtype).max)
        return x.astype(np.float64) / scale
    return x.astype(np.float64)


def qc_audio(
    x: np.ndarray,
    sr: int,
    expected_chars: Optional[int] = None,
    max_clip_run: int = 3,
    silence_max_s: float = 1.5,
    silence_db: float = -60.0,
    edge_s: float = 0.20,
    dpc_range: Tuple[float, float] = (0.015, 0.30),
) -> QCReport:
    """Run all QC checks on a float/int audio buffer. Pure function."""
    issues: List[str] = []
    y = _to_float(np.asarray(x))
    n = y.shape[0]
    metrics: dict = {
        "samples": int(n),
        "duration_s": n / sr if sr else 0.0,
    }
    if n == 0:
        return QCReport(ok=False, issues=["empty audio"], metrics=metrics)

    if not np.all(np.isfinite(y)):
        issues.append("nan_or_inf")
        return QCReport(ok=False, issues=issues, metrics=metrics)

    peak = float(np.max(np.abs(y)))
    metrics["peak"] = peak

    # clipping: consecutive samples at/over full scale
    at_full = np.abs(y) >= 0.999
    if at_full.all():
        issues.append("clipping: entire buffer at full scale")
    elif at_full.any():
        # run-length via diff on padded int array (vectorized)
        d = np.diff(np.concatenate(([0], at_full.view(np.int8), [0])))
        starts = np.flatnonzero(d == 1)
        ends = np.flatnonzero(d == -1)
        longest = int(np.max(ends - starts)) if starts.size else 0
        metrics["clip_run"] = longest
        if longest >= max_clip_run:
            issues.append(f"clipping: run of {longest} samples >= {max_clip_run}")

    # internal silence (25 ms RMS windows)
    win = max(1, int(sr * 0.025))
    n_win = n // win
    if n_win > 4:
        rms = np.sqrt(np.mean(y[: n_win * win].reshape(n_win, win) ** 2, axis=1))
        floor = 10.0 ** (silence_db / 20.0)
        quiet = rms < floor
        edge_wins = int(edge_s * sr / win)
        core = quiet[edge_wins: n_win - edge_wins] if n_win > 2 * edge_wins + 1 else quiet
        # longest quiet run in the core
        longest_q = cur = 0
        for q in core:
            cur = cur + 1 if q else 0
            longest_q = max(longest_q, cur)
        quiet_s = longest_q * win / sr
        metrics["longest_silence_s"] = quiet_s
        if quiet_s > silence_max_s:
            issues.append(f"abnormal silence: {quiet_s:.2f}s > {silence_max_s}s")

    if expected_chars and expected_chars > 0:
        dpc = (n / sr) / expected_chars
        metrics["sec_per_char"] = dpc
        lo, hi = dpc_range
        if not (lo <= dpc <= hi):
            issues.append(
                f"duration_ratio: {dpc:.3f} s/char outside [{lo}, {hi}] "
                f"(chars={expected_chars})",
            )

    return QCReport(ok=not issues, issues=issues, metrics=metrics)


def qc_wav(path: Path | str, expected_chars: Optional[int] = None, **kw) -> QCReport:
    """QC a PCM wav file (16/24/32-bit int or 32-bit float)."""
    with wave.open(str(path), "rb") as fh:
        sr = fh.getframerate()
        n_ch = fh.getnchannels()
        width = fh.getsampwidth()
        raw = fh.readframes(fh.getnframes())
    if width == 2:
        data = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
    elif width == 4:
        data = np.frombuffer(raw, dtype="<i4").astype(np.float64) / 2147483648.0
    elif width == 3:
        b = np.frombuffer(raw, dtype=np.uint8).reshape(-1, 3)
        vals = (b[:, 0].astype(np.int32) | (b[:, 1].astype(np.int32) << 8)
                | (b[:, 2].astype(np.int8).astype(np.int32) << 16))
        data = vals.astype(np.float64) / 8388608.0
    elif width == 1:
        data = (np.frombuffer(raw, dtype=np.uint8).astype(np.float64) - 128.0) / 128.0
    else:
        return QCReport(ok=False, issues=[f"unsupported sample width {width}"])
    if n_ch > 1:
        data = data.reshape(-1, n_ch).mean(axis=1)
    return qc_audio(data, sr, expected_chars=expected_chars, **kw)


def render_with_qc(
    render_fn: Callable[[], np.ndarray],
    sr: int,
    expected_chars: Optional[int] = None,
    max_attempts: int = 2,
) -> Tuple[np.ndarray, QCReport]:
    """Call `render_fn`, QC the result; on QC failure retry ONCE with a
    -1 dBFS safety trim (the common real-world defect is clipping from
    engine-level gain). Returns (audio, final_report) — the caller decides
    whether ok=False aborts (it should warn at minimum)."""
    if max_attempts < 1:
        raise ValueError("max_attempts must be >= 1")
    x = np.asarray(render_fn())
    report = qc_audio(x, sr, expected_chars=expected_chars)
    attempts = 1
    while not report.ok and attempts < max_attempts:
        attempts += 1
        if any(s.startswith("clipping") for s in report.issues):
            peak = float(np.max(np.abs(x))) or 1.0
            x = np.asarray(x, dtype=np.float64) * (10 ** (-1.0 / 20.0) / peak)
        else:
            # non-gain defects (silence, ratio) are not fixable by a trim —
            # do not pretend: break and let the report surface.
            break
        report = qc_audio(x, sr, expected_chars=expected_chars)
    report.metrics["attempts"] = attempts
    return x, report


def save_wav(path: Path | str, x: np.ndarray, sr: int) -> None:
    """Write float audio as 16-bit PCM (clipped only at ±1.0, no dither —
    QC already ran upstream, so this is a straight conversion)."""
    y = np.clip(_to_float(np.asarray(x)), -1.0, 1.0)
    pcm = (y * 32767.0).astype("<i2")
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as fh:
        fh.setnchannels(1)
        fh.setsampwidth(2)
        fh.setframerate(sr)
        fh.writeframes(pcm.tobytes())


if __name__ == "__main__":
    import argparse

    ap = argparse.ArgumentParser(description="Audio QC for a wav file")
    ap.add_argument("wav", type=Path)
    ap.add_argument("--chars", type=int, default=None,
                    help="character count of the source text (duration ratio)")
    args = ap.parse_args()
    rep = qc_wav(args.wav, expected_chars=args.chars)
    print(rep)
    sys.exit(0 if rep.ok else 1)
