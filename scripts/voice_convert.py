#!/usr/bin/env python3
"""Tone-color (giọng) conversion — apply a reference voice's colour onto a
synthesized take.

Two engines, compared (docs/VOICE_FX.md §tone-colour):

  A. `cepstral` (default, built-in) — spectral-envelope transfer: estimate
     source & reference envelopes by cepstral smoothing (Gaussian lifter on
     log-magnitude spectra), add the envelope DIFFERENCE to the source
     magnitude spectrum, keep the source phase, ISTFT back. Pure numpy/scipy,
     runs offline, no weights, MIT-clean. This is a real, classical algorithm
     (similar to voice-conversion literature's envelope matching), not a
     placeholder for the neural path.

  B. `openvoice` — OpenVoice V2 Tone Color Converter (**MIT**, MyShell):
     invoked through its own Python API when installed (see install note in
     the error message). Kept as an optional import so this module always
     imports, and so the default path never depends on torch.

`download_models.py --engine openvoice` prefetches the converter checkpoint.

CLI:
    python3 scripts/voice_convert.py --input take.wav --ref ref.wav \
        --output colored.wav [--engine cepstral|openvoice] [--preset-strength 1.0]
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
from scipy import ndimage, signal

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))


def _stft(x: np.ndarray, sr: int):
    return signal.stft(np.asarray(x, dtype=np.float64), fs=sr,
                       nperseg=1024, noverlap=768, padded=False)


def _envelope(mag: np.ndarray, lifter_sigma: float) -> np.ndarray:
    """Cepstral-domain smoothing of the log-magnitude spectrum.

    The low-quefrency part of the cepstrum IS the spectral envelope; a
    Gaussian lifter (band-limited cepstrum) estimates it without ringing.
    """
    log_mag = np.log(np.maximum(mag, 1e-8))
    return ndimage.gaussian_filter1d(log_mag, sigma=lifter_sigma, axis=0)


def cepstral_color_transfer(
    source: np.ndarray,
    sr: int,
    reference: np.ndarray,
    ref_sr: int,
    strength: float = 1.0,
    lifter_sigma: float = 16.0,
) -> np.ndarray:
    """Re-colour `source` with the spectral envelope of `reference`.

    strength: 0 = source unchanged, 1 = full envelope match (interpolates
    the envelope delta for partial colouring).
    """
    if not 0.0 <= strength <= 1.0:
        raise ValueError("strength must be in [0, 1]")
    src = np.asarray(source, dtype=np.float64)
    ref = np.asarray(reference, dtype=np.float64)
    if src.size == 0 or ref.size == 0:
        raise ValueError("source and reference must be non-empty")

    f_src, _, xs = _stft(src, sr)
    f_ref, _, ys = _stft(ref, ref_sr)
    mag_s = np.abs(xs)
    env_s = _envelope(mag_s, lifter_sigma)                 # (bins, frames)
    env_r = _envelope(np.abs(ys), lifter_sigma).mean(axis=1)  # static colour
    # reference envelope lives on ITS frequency axis — resample onto source bins
    env_r_on_src = np.interp(f_src, f_ref, env_r)[:, None]

    delta = (env_r_on_src - env_s) * strength
    mag_out = np.exp(np.log(np.maximum(mag_s, 1e-8)) + delta)
    zs = mag_out * np.exp(1j * np.angle(xs))
    _, y = signal.istft(zs, fs=sr, noverlap=768)
    y = y[: src.shape[0]] if y.shape[0] >= src.shape[0] else np.pad(
        y, (0, src.shape[0] - y.shape[0]),
    )
    # No gain normalization here: strength=0 must be bit-faithful to the
    # source. Level policy lives in audio_qc (flags clipping) and save_wav
    # (clips only at ±1.0 on write).
    return y


def openvoice_convert(
    source_wav: Path,
    reference_wav: Path,
    output_wav: Path,
    checkpoint_dir: Path | None = None,
) -> None:
    """OpenVoice V2 tone-colour conversion (MIT) via its own API.

    Honest boundary: the checkpoint + torch are heavy optional deps — if
    they are missing this raises with the exact install commands instead of
    silently degrading to the cepstral path (choose --engine cepstral for
    that on purpose).
    """
    try:
        import torch  # noqa: F401
    except ImportError as exc:  # pragma: no cover - env dependent
        raise RuntimeError(
            "openvoice engine needs torch: pip install torch torchaudio --index-url "
            "https://download.pytorch.org/whl/cpu ; then pip install openvoice "
            "(or clone myshell-ai/OpenVoice). For the offline default use "
            "--engine cepstral.",
        ) from exc
    try:
        from openvoice.api import ToneColorConverter  # type: ignore
    except ImportError as exc:  # pragma: no cover - env dependent
        raise RuntimeError(
            "openvoice package not installed — clone "
            "https://github.com/myshell-ai/OpenVoice (MIT) and pip install -e . ; "
            "weights: python3 scripts/download_models.py --engine openvoice",
        ) from exc

    ckpt = checkpoint_dir or (REPO / "models" / "openvoice")
    if not (ckpt / "checkpoint_v2" / "converter" / "config.json").exists():
        raise RuntimeError(
            f"OpenVoice checkpoint missing under {ckpt} — run "
            "python3 scripts/download_models.py --engine openvoice",
        )
    converter = ToneColorConverter(str(ckpt / "checkpoint_v2" / "converter"),
                                   device="cpu")
    converter.convert(
        audio_src_path=str(source_wav),
        src_se_path=None,
        ref_se_path=str(reference_wav),
        output_path=str(output_wav),
        tau=0.3,
    )


def list_engines() -> list[str]:
    return ["cepstral", "openvoice"]


if __name__ == "__main__":
    from scipy.io import wavfile

    ap = argparse.ArgumentParser(description="Tone-colour conversion")
    ap.add_argument("--input", type=Path, required=True)
    ap.add_argument("--ref", type=Path, required=True)
    ap.add_argument("--output", type=Path, required=True)
    ap.add_argument("--engine", choices=list_engines(), default="cepstral")
    ap.add_argument("--strength", type=float, default=1.0)
    args = ap.parse_args()

    if args.engine == "openvoice":
        openvoice_convert(args.input, args.ref, args.output)
        print(f"wrote {args.output} (openvoice)")
        sys.exit(0)

    sr_s, src = wavfile.read(args.input)
    sr_r, ref = wavfile.read(args.ref)
    src_f = src.astype(np.float64) / 32768.0
    ref_f = ref.astype(np.float64) / 32768.0
    if src.ndim > 1:
        src_f = src_f.mean(axis=1)
    if ref.ndim > 1:
        ref_f = ref_f.mean(axis=1)
    out = cepstral_color_transfer(src_f, int(sr_s), ref_f, int(sr_r),
                                  strength=args.strength)
    wavfile.write(args.output, int(sr_s),
                  (np.clip(out, -1, 1) * 32767).astype(np.int16))
    print(f"wrote {args.output} (cepstral, strength={args.strength})")
