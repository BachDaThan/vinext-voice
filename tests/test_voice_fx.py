"""DSP tests for scripts/voice_fx.py, audio_qc.py, voice_convert.py.

All signals are synthetic (sines/noise) — no model weights needed, no
network, runs in the sandbox AND in CI.
"""
from __future__ import annotations

import sys
import unittest
from pathlib import Path

import numpy as np

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts.audio_qc import qc_audio, render_with_qc, save_wav  # noqa: E402
from scripts.voice_convert import cepstral_color_transfer  # noqa: E402
from scripts.voice_fx import (  # noqa: E402
    EMOTION_PRESETS,
    apply_preset,
    brightness,
    change_pitch,
    change_speed,
    insert_pauses,
    list_presets,
    radio,
    render_passages,
    reverb,
)

SR = 24000


def tone(seconds: float = 1.0, freq: float = 220.0, sr: int = SR) -> np.ndarray:
    t = np.arange(int(seconds * sr)) / sr
    return 0.4 * np.sin(2 * np.pi * freq * t)


def noisy(seconds: float = 1.0, sr: int = SR, seed: int = 7) -> np.ndarray:
    rng = np.random.default_rng(seed)
    return rng.standard_normal(int(seconds * sr)) * 0.3


class TestSpeed(unittest.TestCase):
    def test_duration_scales_and_pitch_preserved(self):
        x = tone(1.0, 220.0)
        y = change_speed(x, SR, ratio=1.5)
        self.assertAlmostEqual(len(y) / len(x), 1 / 1.5, delta=0.06)
        # pitch preserved: dominant peak stays at 220 Hz
        for sig in (x, y):
            spec = np.abs(np.fft.rfft(sig * np.hanning(len(sig))))
            peak_hz = np.fft.rfftfreq(len(sig), 1 / SR)[np.argmax(spec)]
            self.assertAlmostEqual(peak_hz, 220.0, delta=15.0)

    def test_ratio_one_is_identity(self):
        x = tone(0.5)
        np.testing.assert_array_equal(change_speed(x, SR, 1.0), x)

    def test_no_nan_on_short_input(self):
        y = change_speed(tone(0.02), SR, 2.0)
        self.assertTrue(np.all(np.isfinite(y)))
        self.assertGreater(len(y), 0)


class TestPitch(unittest.TestCase):
    def test_pitch_moves_duration_holds(self):
        x = tone(1.0, 220.0)
        y = change_pitch(x, SR, semitones=4.0)  # +4 st -> ~277 Hz
        self.assertAlmostEqual(len(y), len(x), delta=int(0.06 * SR))
        spec = np.abs(np.fft.rfft(y * np.hanning(len(y))))
        peak_hz = np.fft.rfftfreq(len(y), 1 / SR)[np.argmax(spec)]
        self.assertAlmostEqual(peak_hz, 220.0 * 2 ** (4 / 12), delta=12.0)

    def test_negative_semitones(self):
        y = change_pitch(tone(0.6, 330.0), SR, -3.0)
        self.assertTrue(np.all(np.isfinite(y)))
        spec = np.abs(np.fft.rfft(y * np.hanning(len(y))))
        peak_hz = np.fft.rfftfreq(len(y), 1 / SR)[np.argmax(spec)]
        self.assertAlmostEqual(peak_hz, 330.0 * 2 ** (-3 / 12), delta=12.0)


class TestTimbreAndSpace(unittest.TestCase):
    def test_brightness_raises_high_band_energy(self):
        x = noisy(0.5)
        y = brightness(x, SR, gain_db=8.0)
        def high_ratio(sig):
            spec = np.abs(np.fft.rfft(sig))
            freqs = np.fft.rfftfreq(len(sig), 1 / SR)
            return float(spec[freqs > 3000].sum() / (spec.sum() + 1e-9))
        self.assertGreater(high_ratio(y), high_ratio(x))

    def test_reverb_extends_tail_and_keeps_finite(self):
        x = tone(0.4, 440.0)
        y = reverb(x, SR, mix=0.3, decay_s=0.8)
        self.assertTrue(np.all(np.isfinite(y)))
        self.assertEqual(len(y), len(x))  # lfilter keeps length
        # wet mix changes the signal
        self.assertGreater(float(np.max(np.abs(y - x))), 1e-4)

    def test_radio_bandlimits(self):
        x = noisy(0.5)
        y = radio(x, SR)
        spec = np.abs(np.fft.rfft(y))
        freqs = np.fft.rfftfreq(len(y), 1 / SR)
        low = float(spec[(freqs > 50) & (freqs < 250)].sum())
        mid = float(spec[(freqs > 1000) & (freqs < 3000)].sum())
        # 4th-order bandpass: everything below 300 Hz is crushed vs midband
        self.assertGreater(mid, low * 20)


class TestPresets(unittest.TestCase):
    def test_all_presets_run_clean(self):
        x = tone(0.5, 300.0)
        for name in list_presets():
            y = apply_preset(x, SR, name)
            self.assertTrue(np.all(np.isfinite(y)), name)
            self.assertGreater(len(y), int(0.3 * SR), name)

    def test_cute_is_brighter_and_higher_than_sad(self):
        x = noisy(0.5, seed=3)
        cute = apply_preset(x, SR, "cute")
        sad = apply_preset(x, SR, "sad")
        def centroid(sig):
            spec = np.abs(np.fft.rfft(sig))
            freqs = np.fft.rfftfreq(len(sig), 1 / SR)
            return float((freqs * spec).sum() / (spec.sum() + 1e-9))
        self.assertGreater(centroid(cute), centroid(sad))

    def test_unknown_preset_raises(self):
        with self.assertRaises(ValueError):
            apply_preset(tone(0.1), SR, "rage")


class TestRhythmPipeline(unittest.TestCase):
    def test_insert_pauses_exact_length(self):
        segs = [tone(0.2), tone(0.3)]
        delays = [0.5, 0.0]
        out = insert_pauses(segs, SR, delays)
        expect = int(0.2 * SR) + int(0.5 * SR) + int(0.3 * SR)
        self.assertEqual(len(out), expect)
        # the pause region is silent
        mid = out[int(0.25 * SR):int(0.6 * SR)]
        self.assertLess(float(np.max(np.abs(mid))), 1e-9)

    def test_delay_count_mismatch_raises(self):
        with self.assertRaises(ValueError):
            insert_pauses([tone(0.1)], SR, [0.1, 0.2])

    def test_render_passages_end_to_end(self):
        def fake_synth(sentence: str) -> np.ndarray:
            # amplitude encodes the sentence so we can count segments
            return tone(0.15, freq=200.0 + 50.0 * len(sentence) % 400)

        out = render_passages(["Một.", "Hai!", "Ba?"], fake_synth, SR,
                              preset="normal")
        self.assertTrue(np.all(np.isfinite(out)))
        # 3 segments + one trailing silence after each (the last delay is
        # the capped 0.20 s tail — insert_pauses writes delays 1:1)
        from scripts.vi_text import rhythm_delays
        delays = rhythm_delays(["Một.", "Hai!", "Ba?"])
        expect = int(0.15 * SR) * 3 + int(round(sum(delays) * SR))
        self.assertAlmostEqual(len(out), expect, delta=int(0.05 * SR))


class TestAudioQC(unittest.TestCase):
    def test_clean_tone_passes(self):
        x = tone(1.0)
        # 1.0 s at ~0.07 s/char is ~14 characters of speech
        rep = qc_audio(x, SR, expected_chars=14)
        self.assertTrue(rep.ok, rep)

    def test_silence_detected(self):
        x = np.concatenate([tone(0.3), np.zeros(int(2.5 * SR)), tone(0.3)])
        rep = qc_audio(x, SR)
        self.assertFalse(rep.ok)
        self.assertTrue(any("silence" in i for i in rep.issues))

    def test_duration_ratio_detected(self):
        x = tone(0.1)
        rep = qc_audio(x, SR, expected_chars=500)  # way too short for 500 chars
        self.assertFalse(rep.ok)
        self.assertTrue(any("duration_ratio" in i for i in rep.issues))

    def test_nan_detected(self):
        x = tone(0.2)
        x[10] = np.nan
        self.assertFalse(qc_audio(x, SR).ok)

    def test_save_and_qc_wav_roundtrip(self):
        import tempfile
        from scripts.audio_qc import qc_wav
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "t.wav"
            save_wav(p, tone(0.5), SR)
            rep = qc_wav(p, expected_chars=7)  # 0.5 s at ~0.07 s/char
            self.assertTrue(rep.ok, rep)

    def test_render_with_qc_non_gain_failure_no_infinite_retry(self):
        calls = {"n": 0}

        def broken():
            calls["n"] += 1
            return np.concatenate([tone(0.1), np.zeros(int(3 * SR))])

        _, rep = render_with_qc(broken, SR)
        self.assertFalse(rep.ok)
        self.assertEqual(calls["n"], 1)  # silence is not "healed" by a trim


class TestToneColorTransfer(unittest.TestCase):
    def test_envelope_moves_toward_reference(self):
        rng = np.random.default_rng(11)
        src = rng.standard_normal(int(1.0 * SR)) * 0.3          # bright (flat)
        ref = np.convolve(rng.standard_normal(int(1.0 * SR)),
                          np.ones(64) / 64, mode="same") * 0.3  # dark (smoothed)
        out = cepstral_color_transfer(src, SR, ref, SR, strength=1.0)

        def high_ratio(sig):
            spec = np.abs(np.fft.rfft(sig * np.hanning(len(sig))))
            freqs = np.fft.rfftfreq(len(sig), 1 / SR)
            return float(spec[freqs > 4000].sum() / (spec.sum() + 1e-9))

        r_src, r_ref, r_out = high_ratio(src), high_ratio(ref), high_ratio(out)
        self.assertLess(r_out, r_src)          # moved away from bright source
        self.assertGreater(r_out, r_ref * 0.5)  # and towards the dark reference
        self.assertTrue(np.all(np.isfinite(out)))

    def test_strength_zero_is_identity_magnitude(self):
        rng = np.random.default_rng(5)
        src = rng.standard_normal(int(0.5 * SR)) * 0.3
        ref = np.convolve(src, np.ones(32) / 32, mode="same")
        out = cepstral_color_transfer(src, SR, ref, SR, strength=0.0)
        # strength 0 = magnitude preserved (ISTFT roundtrip tolerance);
        # compare an interior window to skip the transform's edge frames
        n_cmp = int(0.4 * SR)
        np.testing.assert_allclose(np.abs(np.fft.rfft(out[:n_cmp])),
                                   np.abs(np.fft.rfft(src[:n_cmp])),
                                   rtol=2e-3, atol=2e-3)

    def test_invalid_strength_raises(self):
        with self.assertRaises(ValueError):
            cepstral_color_transfer(tone(0.2), SR, tone(0.2), SR, strength=1.5)


if __name__ == "__main__":
    unittest.main()
