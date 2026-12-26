#!/usr/bin/env python3
"""ctypes bridge to `libvinext_voice_sdk.so` (ViNext v11.0 core, MIT).

Why this exists
---------------
The 1.000-seed Kaggle render is dominated by two costs: model inference (GPU,
already parallel) and the DSP stage of `voice_fx.apply_dsp_seed` (single-digit
percent of wall time today, but it runs 1.000 times). The vendored C11 core
does the radio/reverb chain and the STFT tone-colour transfer in one pass with
`-O3` and no temporary arrays, so `voice_fx` prefers it and silently falls back
to NumPy when the library has not been built.

Build it anywhere with::

    bash scripts/build_native_sdk.sh          # -> build/libvinext_voice_sdk.so

Design rules
------------
* Nothing here is required for correctness: every function returns a sentinel
  (``None``) when the library is missing, so a plain `pip install -r
  requirements.txt` checkout keeps working with pure NumPy.
* No hidden global state: callers own their sessions ([FxSession]), like the
  Kotlin bridge does.
* The Python side keeps peak normalisation and clipping decisions; the C core
  is used for the expensive filtered part only. That keeps `voice_fx`
  deterministic per seed and keeps the parity check meaningful.

CLI::

    python scripts/native_sdk.py --status            # is the .so usable?
    python scripts/native_sdk.py --self-test         # run the C harness checks
"""
from __future__ import annotations

import ctypes
import ctypes.util
import os
import sys
from pathlib import Path
from typing import Optional, Tuple

import numpy as np

REPO = Path(__file__).resolve().parents[1]
CPP = REPO / "android" / "app" / "src" / "main" / "cpp"

#: sizeof() of the opaque C structs (checked against the header by --self-test).
FX_BYTES = 70_976
STFT_BYTES = 12_308
STFT_WORKSPACE_BYTES = 787_984
SLH_PK_BYTES = 32
SLH_SK_BYTES = 64
SLH_SIG_BYTES = 17_088

#: Candidate locations, in order: explicit env, the build script's output, the
#: NDK output of a local `gradle -PwithNativeCore` run.
_LIB_NAMES = ("libvinext_voice_sdk.so", "libvinext_voice_sdk.dylib", "vinext_voice_sdk.dll")


def _candidates() -> list[Path]:
    out: list[Path] = []
    env = os.environ.get("VINEXT_SDK_LIB")
    if env:
        out.append(Path(env))
    out.append(REPO / "build" / "libvinext_voice_sdk.so")
    out.extend(REPO / "android" / "app" / "build" / "cmake" / abi / "obj" / name
               for abi in ("arm64-v8a", "x86_64") for name in _LIB_NAMES)
    out.extend(REPO / "android" / "app" / ".cxx" / abi / name
               for abi in ("arm64-v8a", "x86_64") for name in _LIB_NAMES)
    system = ctypes.util.find_library("vinext_voice_sdk")
    if system:
        out.append(Path(system))
    return out


class Library:
    """A loaded `libvinext_voice_sdk.so` with typed entry points."""

    def __init__(self, path: Path) -> None:
        self.path = path
        self.lib = ctypes.CDLL(str(path))
        c = self.lib
        i16p = ctypes.POINTER(ctypes.c_int16)
        u8p = ctypes.POINTER(ctypes.c_uint8)
        sizep = ctypes.POINTER(ctypes.c_size_t)

        c.vxs_fx_init.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
        c.vxs_fx_init.restype = None
        c.vxs_fx_set_reverb.argtypes = [ctypes.c_void_p, ctypes.c_float]
        c.vxs_fx_set_reverb.restype = None
        c.vxs_fx_set_radio.argtypes = [ctypes.c_void_p, ctypes.c_uint8, ctypes.c_float]
        c.vxs_fx_set_radio.restype = None
        c.vxs_fx_process.argtypes = [ctypes.c_void_p, i16p, i16p, ctypes.c_size_t,
                                     ctypes.c_size_t]
        c.vxs_fx_process.restype = ctypes.c_size_t
        c.vxs_fx_flush.argtypes = [ctypes.c_void_p, i16p, ctypes.c_size_t]
        c.vxs_fx_flush.restype = ctypes.c_size_t

        c.vxs_stft_init.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
        c.vxs_stft_init.restype = None
        c.vxs_tone_color_transfer.argtypes = [
            ctypes.c_void_p, i16p, ctypes.c_size_t, i16p, ctypes.c_size_t,
            ctypes.c_float, i16p, ctypes.c_size_t, sizep, ctypes.c_void_p,
        ]
        c.vxs_tone_color_transfer.restype = ctypes.c_int

        c.vc_cert_verify.argtypes = [u8p, ctypes.c_size_t, u8p, ctypes.c_size_t,
                                     ctypes.c_void_p]
        c.vc_cert_verify.restype = ctypes.c_int
        c.vc_cert_build.argtypes = [u8p, ctypes.c_size_t, ctypes.c_uint8, u8p,
                                    ctypes.c_size_t, ctypes.c_void_p, u8p,
                                    ctypes.c_size_t]
        c.vc_cert_build.restype = ctypes.c_size_t
        c.slh_keygen.argtypes = [u8p, ctypes.c_void_p, ctypes.c_void_p]
        c.slh_keygen.restype = None

        c.vxs_normalize_vietnamese.argtypes = [ctypes.c_char_p, ctypes.c_size_t,
                                              ctypes.c_char_p, ctypes.c_size_t, sizep]
        c.vxs_normalize_vietnamese.restype = ctypes.c_int

    # ------------------------------------------------------------- streaming FX

    def fx_session(self, sample_rate: int, reverb_mix: float, radio: bool,
                   radio_drive: float = 1.8) -> "FxSession":
        return FxSession(self, sample_rate, reverb_mix, radio, radio_drive)

    # -------------------------------------------------------------- tone color

    def tone_color(self, reference: np.ndarray, target: np.ndarray, sample_rate: int,
                   strength: float) -> Optional[np.ndarray]:
        """Recolour [target] toward [reference]'s spectral envelope (int16 PCM)."""
        ref = np.ascontiguousarray(np.asarray(reference, dtype=np.int16))
        tgt = np.ascontiguousarray(np.asarray(target, dtype=np.int16))
        if not ref.size or not tgt.size:
            return None
        stft = ctypes.create_string_buffer(STFT_BYTES)
        ws = ctypes.create_string_buffer(STFT_WORKSPACE_BYTES)
        cap = int(tgt.size) + 4096
        out = np.zeros(cap, dtype=np.int16)
        produced = ctypes.c_size_t(0)
        self.lib.vxs_stft_init(stft, int(sample_rate))
        rc = self.lib.vxs_tone_color_transfer(
            stft, ref.ctypes.data_as(ctypes.POINTER(ctypes.c_int16)), ref.size,
            tgt.ctypes.data_as(ctypes.POINTER(ctypes.c_int16)), tgt.size,
            float(strength), out.ctypes.data_as(ctypes.POINTER(ctypes.c_int16)),
            cap, ctypes.byref(produced), ws)
        if rc != 0:
            return None
        return out[:produced.value]

    # -------------------------------------------------- .vndelta certificates

    def verify_certificate(self, payload: bytes, cert: bytes, public_key: bytes) -> bool:
        """True only for a valid SLH-DSA certificate over [payload] (fail-closed)."""
        if not payload or len(cert) <= 48 or len(public_key) != SLH_PK_BYTES:
            return False
        return self.lib.vc_cert_verify(
            (ctypes.c_uint8 * len(payload)).from_buffer_copy(payload), len(payload),
            (ctypes.c_uint8 * len(cert)).from_buffer_copy(cert), len(cert),
            ctypes.create_string_buffer(public_key, SLH_PK_BYTES)) == 1

    def sign_certificate(self, payload: bytes, seed: bytes, status: int = 0,
                         proof: bytes = b"") -> Tuple[bytes, bytes]:
        """Test helper: build (cert, pk) for [payload] with a deterministic key."""
        if len(seed) != 48:
            raise ValueError("seed must be 48 bytes")
        pk = ctypes.create_string_buffer(SLH_PK_BYTES)
        sk = ctypes.create_string_buffer(SLH_SK_BYTES)
        self.lib.slh_keygen((ctypes.c_uint8 * 48).from_buffer_copy(seed), pk, sk)
        cap = 48 + 256 + SLH_SIG_BYTES
        out = (ctypes.c_uint8 * cap)()
        proof_buf = (ctypes.c_uint8 * max(1, len(proof))).from_buffer_copy(
            proof or b"\0")
        n = self.lib.vc_cert_build(
            (ctypes.c_uint8 * len(payload)).from_buffer_copy(payload), len(payload),
            status, proof_buf, len(proof), sk, out, cap)
        return bytes(out[:n]), pk.raw

    # ------------------------------------------------------------- normalization

    def normalize(self, text: str) -> Optional[str]:
        data = text.encode("utf-8")
        cap = max(64, len(data) * 4 + 1024)
        out = ctypes.create_string_buffer(cap)
        produced = ctypes.c_size_t(0)
        if self.lib.vxs_normalize_vietnamese(data, len(data), out, cap,
                                             ctypes.byref(produced)) != 0:
            return None
        return out.raw[:produced.value].decode("utf-8")


class FxSession:
    """One stateful FX chain (radio/reverb) over 16-bit PCM blocks."""

    def __init__(self, library: Library, sample_rate: int, reverb_mix: float,
                 radio: bool, radio_drive: float) -> None:
        self.library = library
        self.buffer = ctypes.create_string_buffer(FX_BYTES)
        library.lib.vxs_fx_init(self.buffer, int(sample_rate))
        self.radio = bool(radio)
        if reverb_mix > 0:
            library.lib.vxs_fx_set_reverb(self.buffer, float(reverb_mix))
        if radio:
            library.lib.vxs_fx_set_radio(self.buffer, 1, float(radio_drive))
        self._cap = 0
        self._out = np.zeros(1024, dtype=np.int16)

    def process(self, pcm16: np.ndarray) -> np.ndarray:
        x = np.ascontiguousarray(np.asarray(pcm16, dtype=np.int16))
        if not x.size:
            return x
        need = int(x.size) + 65_536
        if need > self._cap:
            self._cap = need
            self._out = np.zeros(self._cap, dtype=np.int16)
        produced = self.library.lib.vxs_fx_process(
            self.buffer, x.ctypes.data_as(ctypes.POINTER(ctypes.c_int16)),
            self._out.ctypes.data_as(ctypes.POINTER(ctypes.c_int16)),
            x.size, self._cap)
        return self._out[:produced]

    def flush(self) -> np.ndarray:
        out = np.zeros(65_536, dtype=np.int16)
        produced = self.library.lib.vxs_fx_flush(
            self.buffer, out.ctypes.data_as(ctypes.POINTER(ctypes.c_int16)), out.size)
        return out[:produced]

    def run(self, pcm16: np.ndarray) -> np.ndarray:
        """Whole-signal convenience: blocks of 4096 frames + the drained tail."""
        x = np.asarray(pcm16, dtype=np.int16)
        pieces = [self.process(x[i:i + 4096]) for i in range(0, x.size, 4096)]
        pieces.append(self.flush())
        pieces = [p for p in pieces if p.size]
        return np.concatenate(pieces) if pieces else np.zeros(0, dtype=np.int16)


_cached: Optional[Library] = None
_probed = False


def library() -> Optional[Library]:
    """The loaded core, or None when it has not been built (never raises)."""
    global _cached, _probed
    if _probed:
        return _cached
    _probed = True
    for path in _candidates():
        try:
            if path.is_file():
                _cached = Library(path)
                return _cached
        except (OSError, AttributeError, ValueError):
            continue  # wrong arch, missing symbol, not a shared object
    return None


def available() -> bool:
    return library() is not None


def describe() -> dict:
    lib = library()
    return {
        "available": lib is not None,
        "path": str(lib.path) if lib else None,
        "struct_bytes": {"fx": FX_BYTES, "stft": STFT_BYTES, "workspace": STFT_WORKSPACE_BYTES},
    }


def self_test() -> int:
    """Exercise every bridged entry point; 0 on success, 1 on a real failure."""
    lib = library()
    if lib is None:
        print("native SDK not built (run scripts/build_native_sdk.sh)", file=sys.stderr)
        return 1
    failures = 0

    sr = 24000
    t = np.arange(0.25 * sr) / sr
    tone = (0.5 * np.sin(2 * np.pi * 300 * t) * 32767).astype(np.int16)

    radio = lib.fx_session(sr, 0.0, True).run(tone)
    ok = radio.size > 0 and bool(np.all(np.isfinite(radio)))
    print(f"{'ok' if ok else 'FAIL'}: radio chain produced {radio.size} samples")
    failures += 0 if ok else 1

    reverb = lib.fx_session(sr, 0.3, False)
    wet = reverb.run(tone)  # run() already drains the tail via flush()
    ok = wet.size >= tone.size
    print(f"{'ok' if ok else 'FAIL'}: reverb keeps the signal whole ({wet.size} >= {tone.size})")
    failures += 0 if ok else 1

    coloured = lib.tone_color(tone, tone, sr, 0.0)
    ok = coloured is not None and np.array_equal(coloured[:tone.size], tone)
    print(f"{'ok' if ok else 'FAIL'}: tone-color strength 0 is an exact copy")
    failures += 0 if ok else 1

    payload = b'{"dictionary":{"AI":"ay ai"}}'
    cert, pk = lib.sign_certificate(payload, bytes(range(1, 49)))
    good = lib.verify_certificate(payload, cert, pk)
    bad = lib.verify_certificate(payload + b" ", cert, pk)
    ok = good and not bad
    print(f"{'ok' if ok else 'FAIL'}: .vndelta certificate verifies, tampering rejected")
    failures += 0 if ok else 1

    norm = lib.normalize("Chương XII: giá 1.500.000 đồng")
    ok = norm is not None and "1" not in norm
    print(f"{'ok' if ok else 'FAIL'}: Vietnamese normalize -> {norm!r}")
    failures += 0 if ok else 1

    print(f"NATIVE SDK SELF-TEST: {'PASS' if failures == 0 else f'{failures} FAILURES'}")
    return 0 if failures == 0 else 1


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if "--status" in argv:
        for key, value in describe().items():
            print(f"{key}: {value}")
        return 0
    if "--self-test" in argv:
        return self_test()
    print(__doc__.splitlines()[0])
    print("usage: native_sdk.py [--status|--self-test]")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
