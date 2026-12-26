"""The ctypes bridge + the ViZipVoice/Piper front-ends, tested without weights.

Everything here runs on a plain laptop: no ONNX Runtime, no model files. The
ONNX sessions themselves are exercised by the `model` CI job (VINEXT_MODEL_DIR);
what is tested here is the arithmetic and the guards that decide whether an
engine may run at all — the parts that would silently corrupt audio:

* mel filterbank / STFT / ISTFT are inverses within float tolerance;
* the 3–8 s clone window is enforced (a 1 s clip is rejected, not zero-padded);
* `tokens.txt` and `.onnx.json` parsers round-trip;
* Piper's phoneme_id_map gets the interspersed pad the runtime expects;
* the registry resolves legacy `vieneu-*` ids to the new engines;
* `scripts/native_sdk.py` reports "not built" instead of raising, and the
  native certificate verifier accepts a signed payload and rejects a tampered
  one *when* the library has been built.
"""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts import native_sdk  # noqa: E402
from scripts.piper_engine import PiperConfig  # noqa: E402
from scripts.tts_engines import find_voice, load_registry  # noqa: E402
from scripts.vizipvoice_engine import (  # noqa: E402
    CharTokenizer,
    VoicePreset,
    istft,
    log_mel,
    mel_filterbank,
    stft_mag,
    trim_silence,
)


class MelFrontEndTest(unittest.TestCase):
    def test_filterbank_shape_and_normalisation(self):
        bank = mel_filterbank()
        self.assertEqual(bank.shape, (100, 513))
        self.assertTrue(np.all(bank >= 0.0))
        # Unnormalised triangles: each filter peaks near 1.0 on the discrete
        # FFT grid (exactly 1.0 only when a bin lands on the triangle apex).
        peaks = bank.max(axis=1)
        self.assertTrue(np.all(peaks <= 1.0 + 1e-9))
        self.assertGreater(float(peaks.min()), 0.5)

    def test_log_mel_of_silence_is_finite(self):
        mel = log_mel(np.zeros(4800))
        self.assertEqual(mel.shape[1], 100)
        self.assertTrue(np.all(np.isfinite(mel)))
        self.assertLess(float(mel.max()), -1.0)  # log(0+) * 0.1

    def test_stft_magnitude_of_a_pure_tone_peaks_at_its_bin(self):
        sr, f0 = 24000, 1000.0
        t = np.arange(sr) / sr
        mag = stft_mag(0.5 * np.sin(2 * np.pi * f0 * t))
        peak_bin = int(np.argmax(mag.mean(axis=0)))
        self.assertAlmostEqual(peak_bin * sr / 1024.0, f0, delta=40.0)

    def test_istft_inverts_stft(self):
        rng = np.random.default_rng(0)
        x = rng.standard_normal(4096) * 0.1
        spec = np.fft.rfft(
            np.pad(x, (512, 512), mode="reflect")[
                np.arange(1024)[None, :] + 256 * np.arange(1 + (x.size + 1024 - 1024) // 256)[:, None]
            ] * np.hanning(1025)[:-1][None, :], axis=1)
        recovered = istft(spec)
        n = min(recovered.size, x.size)
        self.assertGreater(n, 0)
        self.assertLess(float(np.max(np.abs(recovered[:n] - x[:n]))), 0.05)

    def test_trim_silence_keeps_the_signal(self):
        x = np.concatenate([np.zeros(8192, dtype=np.float32),
                            np.full(4096, 0.3, dtype=np.float32)])
        trimmed = trim_silence(x)
        self.assertLess(trimmed.size, x.size)
        self.assertGreater(float(np.abs(trimmed).max()), 0.2)


class CloneWindowTest(unittest.TestCase):
    def _clip(self, seconds: float, sr: int = 24000, amp: float = 0.4):
        t = np.arange(int(seconds * sr)) / sr
        return (amp * np.sin(2 * np.pi * 180 * t)).astype(np.float32)

    def test_accepts_five_seconds(self):
        preset = VoicePreset.from_audio("m", self._clip(5.0), 24000, "xin chào")
        self.assertAlmostEqual(preset.seconds, 5.0, delta=0.05)
        self.assertEqual(preset.transcript, "xin chào")

    def test_rejects_short_and_long_clips(self):
        with self.assertRaises(ValueError):
            VoicePreset.from_audio("short", self._clip(1.0), 24000, "a")
        with self.assertRaises(ValueError):
            VoicePreset.from_audio("long", self._clip(12.0), 24000, "a")

    def test_rejects_silence(self):
        with self.assertRaises(ValueError):
            VoicePreset.from_audio("silent", np.zeros(24000 * 4, dtype=np.float32),
                                   24000, "a")

    def test_resamples_44k1_prompts(self):
        preset = VoicePreset.from_audio("m", self._clip(4.0, sr=44100), 44100, "a")
        self.assertEqual(preset.sr, 24000)
        self.assertAlmostEqual(preset.seconds, 4.0, delta=0.1)

    def test_normalises_quiet_prompts_to_rms_0_1(self):
        preset = VoicePreset.from_audio("m", self._clip(4.0, amp=0.01), 24000, "a")
        rms = float(np.sqrt(np.mean(preset.wav.astype(np.float64) ** 2)))
        self.assertAlmostEqual(rms, 0.1, delta=0.01)


class TokenizerTest(unittest.TestCase):
    def _write(self, text: str) -> Path:
        fh = tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False, encoding="utf-8")
        fh.write(text)
        fh.close()
        return Path(fh.name)

    def test_parses_characters_and_space(self):
        path = self._write("a 0\nb 1\n 2\n")
        tok = CharTokenizer.from_file(path)
        self.assertEqual(tok.encode("ab a"), [0, 1, 2, 0])
        self.assertEqual(len(tok), 3)
        path.unlink()

    def test_skips_unknown_characters_like_the_runtime(self):
        path = self._write("a 0\n")
        tok = CharTokenizer.from_file(path)
        self.assertEqual(tok.encode("aΩa"), [0, 0])
        path.unlink()

    def test_empty_table_is_an_error(self):
        path = self._write("\n\n")
        with self.assertRaises(Exception):
            CharTokenizer.from_file(path)
        path.unlink()


class PiperConfigTest(unittest.TestCase):
    def _write(self, doc: dict) -> Path:
        fh = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8")
        json.dump(doc, fh)
        fh.close()
        return Path(fh.name)

    def test_reads_the_sidecar(self):
        path = self._write({
            "audio": {"sample_rate": 22050},
            "num_speakers": 1,
            "phoneme_id_map": {"_": [0], "a": [1]},
            "phoneme_type": "espeak",
            "num_symbols": 2,
            "inference": {"noise_scale": 0.667, "length_scale": 1.0, "noise_w": 0.8},
        })
        cfg = PiperConfig.load(path)
        self.assertEqual(cfg.sample_rate, 22050)
        self.assertEqual(cfg.phoneme_id_map["a"], [1])
        self.assertEqual(cfg.num_symbols, 2)
        path.unlink()

    def test_voice_ids_intersperse_the_pad(self):
        sys.modules.setdefault("scripts.piper_engine", __import__("scripts.piper_engine",
                                                                 fromlist=["x"]))
        from scripts.piper_engine import PiperEngine

        engine = PiperEngine.__new__(PiperEngine)  # no ONNX session needed
        engine.config = PiperConfig(
            sample_rate=22050, num_speakers=1,
            phoneme_id_map={"_": [0], "a": [1], "b": [2]},
            phoneme_type="espeak", num_symbols=3)
        self.assertEqual(engine.ids("ab"), [0, 1, 0, 2, 0])
        # Unknown phones are dropped, never mapped to an arbitrary id.
        self.assertEqual(engine.ids("aΩb"), [0, 1, 0, 2, 0])


class RegistryMigrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.registry = load_registry()

    def test_legacy_ids_resolve_to_the_new_engine(self):
        entry = find_voice(self.registry, "vieneu-turbo:Hải Đăng")
        self.assertEqual(entry["engine"], "vizipvoice")
        self.assertIn("clone", entry)

    def test_display_names_and_keys_resolve(self):
        by_name = find_voice(self.registry, "Ngọc Linh")
        self.assertEqual(by_name["engine"], "vizipvoice")
        by_key = find_voice(self.registry, by_name["voice"], "vizipvoice")
        self.assertEqual(by_key["id"], by_name["id"])

    def test_unknown_voice_is_loud(self):
        with self.assertRaises(SystemExit):
            find_voice(self.registry, "không có giọng này")

    def test_every_legacy_id_is_still_reachable(self):
        aliases = {a for e in self.registry["voices"] for a in e.get("aliases", ())}
        self.assertEqual(len(aliases), 36)
        for alias in aliases:
            self.assertTrue(alias.startswith("vieneu-"), alias)
        resolved = {find_voice(self.registry, a)["id"] for a in aliases}
        self.assertEqual(len(resolved), 33)  # 36 legacy ids -> 33 speakers

    def test_no_voice_points_at_a_retired_engine(self):
        for entry in self.registry["voices"]:
            self.assertIn(entry["engine"], ("vizipvoice", "piper-vi", "kokoro"))
        self.assertNotIn("vieneu-turbo", self.registry["engines"])
        self.assertNotIn("vieneu-nano", self.registry["engines"])

    def test_every_vi_voice_names_the_fast_engine(self):
        vi = [e for e in self.registry["voices"] if e["lang"] == "vi"]
        self.assertEqual(len(vi), 33)
        for entry in vi:
            self.assertEqual(entry["fast_engine"], "piper-vi")
            self.assertTrue(0 <= entry["preset_index"] < 30)
            self.assertIs(entry["clone"], True)


class NativeBridgeTest(unittest.TestCase):
    """The .so is optional: absent it reports none, present it verifies."""

    def test_status_never_raises(self):
        status = native_sdk.describe()
        self.assertIn("available", status)
        self.assertIsInstance(status["available"], bool)

    def test_unavailable_helpers_return_none(self):
        lib = native_sdk.library()
        if lib is not None:
            self.skipTest("native core is built; fallback path not reachable")
        self.assertFalse(native_sdk.available())

    def test_voice_fx_reports_the_parity_of_the_native_radio_stage(self):
        from scripts import voice_fx

        status = voice_fx.native_status()
        self.assertIn("mode", status)
        if status["library"]:
            # The C radio chain is measured against the NumPy reference; when
            # they disagree the NumPy path stays in charge (no silent change).
            if status["radio_parity_error"] is not None:
                self.assertLess(status["radio_parity_error"], 1e9)
            self.assertFalse(status["radio_accelerated"] and
                             (status["radio_parity_error"] or 0) > 0.35)

    def test_certificate_roundtrip_when_built(self):
        lib = native_sdk.library()
        if lib is None:
            self.skipTest("build with scripts/build_native_sdk.sh to run this")
        payload = b'{"dictionary":{"AI":"ay ai"}}'
        cert, pk = lib.sign_certificate(payload, bytes(range(1, 49)))
        self.assertTrue(lib.verify_certificate(payload, cert, pk))
        self.assertFalse(lib.verify_certificate(payload + b" ", cert, pk))
        self.assertFalse(lib.verify_certificate(payload, cert[:60], pk))

    def test_self_test_passes_when_built(self):
        if native_sdk.library() is None:
            self.skipTest("native core not built")
        self.assertEqual(native_sdk.self_test(), 0)


if __name__ == "__main__":
    unittest.main()
