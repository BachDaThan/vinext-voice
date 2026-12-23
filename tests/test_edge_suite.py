"""Hidden Edge-Case Suite — the 4 black-swan scenarios + units for the new
text layer (pronunciation, rhythm, code-switching, license guard).

Scenarios 2 (ModelStore hot-delete / battery) and 3 (NNAPI fallback) are
Android-side and live in the Kotlin JUnit suite (android/app/src/test) —
they run in GitHub Actions, not here. Scenarios 1 and 4 are fully testable
in Python and are covered below.

Run:  python -m unittest discover -s tests -v
"""
from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from router.router import assert_licenses_clean, load_registry  # noqa: E402
from scripts.vi_text import (  # noqa: E402
    chunk_text,
    expand_pronunciation,
    find_pitfalls,
    find_pronunciation_gaps,
    load_pronunciation_dict,
    normalize,
    rhythm_delay,
    rhythm_delays,
    split_languages,
)

STORM_JUNK = "￰​#@$%^&*()[]{}<>|\\`~_+=.,;:'\""


def build_storm_text(target_len: int = 4200) -> str:
    """Disaster #1: a 4000+ char burst mixing junk, cue tags, game terms,
    and inline Japanese/English — exactly what a vBook session can feed us."""
    unit = (
        "Nhân vật chính bật [cười] rồi tung skill HP giảm còn 12 MP, "
        "senpai đứng đó im lặng. "
        "She laughed and said \\\"nice combo, bro!\\\" "
        "こんにちは、先輩です。彼は走った。 "
        "UBND phường cho Guild mới mở quest dungeon难度 cao, "
        "boss xuất hiện — cả team dùng ultimate mà không trúng. "
        f"{STORM_JUNK} "
        "Hạ được boss, cả hội ăn mừng [thở dài] vì mệt quá. "
    )
    out = unit
    while len(out) < target_len:
        out += unit
    return out


class TestDisaster1TextStorm(unittest.TestCase):
    """Thảm họa 1 — bão văn bản hỗn tạp 4000+ ký tự."""

    @classmethod
    def setUpClass(cls):
        cls.raw = build_storm_text()
        cls.expanded = expand_pronunciation(cls.raw)

    def test_storm_is_long_enough(self):
        self.assertGreaterEqual(len(self.raw), 4000)

    def test_expansion_hits_terms_and_keeps_cues(self):
        self.assertNotIn("skill", self.expanded)
        self.assertIn("xờ kiu", self.expanded)
        self.assertIn("xen pai", self.expanded)
        self.assertIn("hát pê", self.expanded)
        # cue tags survive untouched (audio cues, not words)
        self.assertIn("[cười]", self.expanded)
        self.assertIn("[thở dài]", self.expanded)

    def test_chunks_respect_limit_and_join_invariant(self):
        chunks = chunk_text(self.expanded, limit=240)
        self.assertTrue(chunks)
        self.assertTrue(all(len(c) <= 240 for c in chunks),
                        f"chunk over limit: {[len(c) for c in chunks]}")
        self.assertEqual(" ".join(chunks), normalize(self.expanded))

    def test_pitfalls_still_fire_on_storm(self):
        hits = find_pitfalls(self.raw)
        self.assertTrue(any("ký tự" in w for w in hits))       # >1500 chars
        self.assertTrue(any("viết tắt" in w for w in hits))    # UBND-style

    def test_pronunciation_gap_detector(self):
        hits = find_pronunciation_gaps("Boss XYZ dùng QW技能")
        self.assertTrue(any("XYZ" in w for w in hits))

    def test_code_switch_covers_all_three_languages(self):
        segs = split_languages(self.expanded)
        langs = {lang for lang, _ in segs}
        self.assertIn("vi", langs)
        self.assertIn("ja", langs)
        self.assertIn("en", langs)
        # exact reconstruction (NFC)
        import unicodedata
        joined = "".join(chunk for _, chunk in segs)
        self.assertEqual(joined, unicodedata.normalize("NFC", self.expanded))

    def test_deterministic(self):
        self.assertEqual(split_languages(self.raw), split_languages(self.raw))


class TestDisaster4LicenseAndAudio(unittest.TestCase):
    """Thảm họa 4 — ô nhiễm bản quyền + âm thanh lỗi."""

    def test_cc_by_nc_injection_is_blocked(self):
        registry = load_registry()
        poisoned = json.loads(json.dumps(registry))
        poisoned["voices"][0]["license"] = "CC-BY-NC-4.0"
        with self.assertRaises(ValueError) as ctx:
            assert_licenses_clean(poisoned)
        self.assertIn("license guard", str(ctx.exception))

    def test_banned_repo_injection_is_blocked(self):
        registry = load_registry()
        poisoned = json.loads(json.dumps(registry))
        poisoned["voices"][0]["source"] = "facebook/mms-tts-engines"
        with self.assertRaises(ValueError):
            assert_licenses_clean(poisoned)

    def test_unknown_license_is_blocked_too(self):
        registry = load_registry()
        poisoned = json.loads(json.dumps(registry))
        poisoned["voices"][0]["license"] = "Proprietary-Unknown"
        with self.assertRaises(ValueError):
            assert_licenses_clean(poisoned)

    def test_committed_registry_passes(self):
        assert_licenses_clean(load_registry())  # must not raise

    def test_clipped_audio_fails_qc_and_self_heals(self):
        import numpy as np
        from scripts.audio_qc import qc_audio, render_with_qc

        sr = 24000
        clean = 0.5 * np.sin(2 * np.pi * 220 * np.arange(sr) / sr)
        clipped = np.clip(clean * 4.0, -1.0, 1.0)  # flat-topped = clipping
        # 1.0 s of speech ~ 14 chars at 0.07 s/char
        rep_bad = qc_audio(clipped, sr, expected_chars=14)
        self.assertFalse(rep_bad.ok)
        self.assertTrue(any("clipping" in i for i in rep_bad.issues))

        # render_with_qc self-heals gain-based clipping on its one retry
        calls = {"n": 0}

        def render():
            calls["n"] += 1
            return clipped.copy()

        healed, rep = render_with_qc(render, sr, expected_chars=14)
        self.assertEqual(calls["n"], 1)  # heal re-uses the render, no loop
        self.assertTrue(rep.ok, rep)
        self.assertLess(float(np.max(np.abs(healed))), 1.0)
        self.assertEqual(rep.metrics.get("attempts"), 2)

    def test_empty_and_nan_audio_fail(self):
        import numpy as np
        from scripts.audio_qc import qc_audio

        self.assertFalse(qc_audio(np.zeros(0), 24000).ok)
        bad = np.array([0.1, np.nan, 0.2])
        self.assertFalse(qc_audio(bad, 24000).ok)


class TestPronunciationDict(unittest.TestCase):
    def test_schema_and_examples(self):
        entries = load_pronunciation_dict()
        self.assertEqual(entries["HP"], "hát pê")
        self.assertEqual(entries["MP"], "em pê")
        self.assertEqual(entries["skill"], "xờ kiu")
        self.assertEqual(entries["senpai"], "xen pai")

    def test_word_boundary(self):
        self.assertEqual(expand_pronunciation("GHP"), "GHP")       # no match inside
        self.assertEqual(expand_pronunciation("HP"), "hát pê")
        self.assertEqual(expand_pronunciation("hp"), "hát pê")     # case-insensitive

    def test_longest_first(self):
        out = expand_pronunciation("onii-chan")
        self.assertEqual(out, "ô ni chan")
        self.assertNotIn("onii", out)

    def test_no_false_positives_on_vietnamese(self):
        text = "Học phí không phải HP trong bài kiểm tra."
        out = expand_pronunciation(text)
        self.assertIn("Học phí", out)
        self.assertIn("hát pê", out)

    def test_idempotent_for_readings(self):
        once = expand_pronunciation("dùng skill")
        twice = expand_pronunciation(once)
        self.assertEqual(once, twice)


class TestRhythm(unittest.TestCase):
    def test_delays_by_punctuation(self):
        self.assertEqual(rhythm_delay("Hả?"), 0.38)
        self.assertEqual(rhythm_delay("Đi!"), 0.32)
        self.assertEqual(rhythm_delay("Chờ..."), 0.60)
        self.assertEqual(rhythm_delay("Thôi,"), 0.16)
        self.assertGreaterEqual(rhythm_delay("Bình thường."), 0.12)

    def test_last_sentence_capped(self):
        delays = rhythm_delays(["Hả?", "Vậy à."])
        self.assertEqual(delays[-1], 0.20)
        self.assertEqual(rhythm_delays([]), [])


class TestCodeSwitching(unittest.TestCase):
    def test_join_invariant_diverse(self):
        import unicodedata
        cases = [
            "", "  ", "Xin chào thế giới.", "Hello there old buddy",
            "Đi học nào こんにちは bạn!", "Năm 2026 HP boss 9999.",
            "他は走った。 she runs fast", "A b-c_d 123!?…",
            "[cười] thích quá [thở dài]",
        ]
        for t in cases:
            segs = split_languages(t)
            joined = "".join(c for _, c in segs)
            self.assertEqual(joined, unicodedata.normalize("NFC", t), t)

    def test_language_labels(self):
        self.assertEqual(split_languages("こんにちは")[0][0], "ja")
        self.assertEqual(split_languages("Hello there friend")[0][0], "en")
        self.assertEqual(split_languages("Tôi đi học")[0][0], "vi")
        # CJK without kana -> zh; with kana present -> ja
        zh_only = split_languages("你好世界")
        self.assertEqual(zh_only[0][0], "zh")
        mixed = split_languages("你好 こんにちは")
        self.assertEqual({l for l, _ in mixed}, {"ja"})

    def test_pure_ascii_vn_function_words_stay_vi(self):
        segs = split_languages("của tôi và của bạn")
        self.assertTrue(all(l == "vi" for l, _ in segs))


if __name__ == "__main__":
    unittest.main()
