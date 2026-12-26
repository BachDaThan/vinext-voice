"""Unit tests for router/router.py (stdlib unittest, no models needed).

Run from the repo root:  python -m unittest discover -s tests -v
"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from router.router import _lang_matches, fold, list_voices, pick_voice  # noqa: E402


def _entry(id_, engine, lang, gender, **kw):
    e = {
        "id": id_,
        "engine": engine,
        "name": id_.split(":")[-1],
        "voice": id_.split(":")[-1],
        "lang": lang,
        "gender": gender,
        "region": None,
        "style": None,
        "age": None,
        "license": "Apache-2.0",
    }
    e.update(kw)
    return e


# A small synthetic registry covering the real schema shape.
REGISTRY = {
    "schema": "vinext-voice.registry/1",
    "engines": {
        "vieneu-turbo": {"license": "Apache-2.0"},
        "kokoro": {"license": "Apache-2.0"},
    },
    "defaults": {
        "vi": "vieneu-turbo:Hải Đăng",
        "en": "kokoro:af_heart",
    },
    "voices": [
        _entry("vieneu-turbo:Hải Đăng", "vieneu-turbo", "vi", "male",
               region="bac", style="tu_nhien", featured=5,
               description="Nam · Bắc · Phong cách tự nhiên"),
        _entry("vieneu-turbo:Trúc Ly", "vieneu-turbo", "vi", "female",
               region="bac", style="tu_nhien", featured=2,
               description="Nữ · Bắc · Phong cách tự nhiên"),
        _entry("vieneu-turbo:Thục Đoan", "vieneu-turbo", "vi", "female",
               region="nam", style="doc_truyen",
               description="Nữ · Nam · Phong cách kể chuyện"),
        _entry("kokoro:af_heart", "kokoro", "en-US", "female",
               description="Heart"),
        _entry("kokoro:bm_george", "kokoro", "en-GB", "male",
               description="George"),
        _entry("kokoro:jf_alpha", "kokoro", "ja", "female",
               description="Alpha"),
    ],
}


class TestFold(unittest.TestCase):
    def test_diacritics_optional(self):
        self.assertEqual(fold("Bắc"), fold("Bac"))
        self.assertEqual(fold("Nữ"), fold("Nu"))
        self.assertEqual(fold("  Trúc LY "), fold("truc ly"))

    def test_d_stroke_folds_to_d(self):
        # U+0111 has no NFD decomposition; must be mapped explicitly.
        self.assertEqual(fold("Đọc truyện"), fold("doc truyen"))


class TestLangMatch(unittest.TestCase):
    def test_prefix_match(self):
        self.assertTrue(_lang_matches("en", "en-US"))
        self.assertTrue(_lang_matches("en-GB", "en"))
        self.assertTrue(_lang_matches("vi", "vi"))

    def test_mismatch(self):
        self.assertFalse(_lang_matches("vi", "en-US"))
        self.assertFalse(_lang_matches("e", "en"))  # 'e' is Spanish, not English prefix


class TestPickVoice(unittest.TestCase):
    def test_lang_hard_filter(self):
        # Vietnamese request must never return a kokoro voice.
        for _ in range(5):
            picked = pick_voice(REGISTRY, lang="vi")
            self.assertTrue(picked["id"].startswith("vieneu-turbo:"))

    def test_english_matches_both_locales(self):
        picked = pick_voice(REGISTRY, lang="en")
        self.assertIn(picked["id"], ("kokoro:af_heart", "kokoro:bm_george"))

    def test_gender_scores_higher(self):
        picked = pick_voice(REGISTRY, lang="vi", gender="female")
        self.assertEqual(picked["id"], "vieneu-turbo:Trúc Ly")

    def test_region_and_style(self):
        picked = pick_voice(REGISTRY, lang="vi", gender="female", region="nam")
        self.assertEqual(picked["id"], "vieneu-turbo:Thục Đoan")
        picked = pick_voice(REGISTRY, lang="vi", gender="female", region="Bắc",
                            style="tu_nhien")
        self.assertEqual(picked["id"], "vieneu-turbo:Trúc Ly")

    def test_region_diacritics_optional(self):
        a = pick_voice(REGISTRY, lang="vi", region="Bac")
        b = pick_voice(REGISTRY, lang="vi", region="Bắc")
        self.assertEqual(a["id"], b["id"])

    def test_determinism(self):
        first = pick_voice(REGISTRY, lang="vi", gender="male")
        for _ in range(20):
            again = pick_voice(REGISTRY, lang="vi", gender="male")
            self.assertEqual(again["id"], first["id"])

    def test_prefer_wins(self):
        picked = pick_voice(
            REGISTRY, lang="vi", prefer=["vieneu-turbo:Thục Đoan"]
        )
        self.assertEqual(picked["id"], "vieneu-turbo:Thục Đoan")

    def test_engine_filter(self):
        picked = pick_voice(REGISTRY, lang="en", engine="kokoro")
        self.assertEqual(picked["engine"], "kokoro")
        with self.assertRaises(LookupError):
            pick_voice(REGISTRY, lang="vi", engine="kokoro")

    def test_unknown_lang_raises(self):
        with self.assertRaises(LookupError):
            pick_voice(REGISTRY, lang="de")

    def test_soft_attrs_never_fail(self):
        # Unknown gender value must not crash or empty the candidate set.
        picked = pick_voice(REGISTRY, lang="vi", gender="other")
        self.assertTrue(picked["id"].startswith("vieneu-turbo:"))

    def test_explain_sorted(self):
        best, scored = pick_voice(REGISTRY, lang="vi", gender="female", explain=True)
        self.assertEqual(best["id"], scored[0][2]["id"])
        scores = [s for s, _, _ in scored]
        self.assertEqual(scores, sorted(scores, reverse=True))

    def test_engine_rank_breaks_score_ties(self):
        # Equal evidence: the quality engine (ViZipVoice) must beat the fast one
        # (Piper-Vi), regardless of id order.
        reg = {
            "schema": "vinext-voice.registry/1",
            "engines": {},
            "defaults": {},
            "voices": [
                _entry("piper-vi:AAA", "piper-vi", "vi", "female"),
                _entry("vizipvoice:ZZZ", "vizipvoice", "vi", "female"),
            ],
        }
        picked = pick_voice(reg, lang="vi", gender="female")
        self.assertEqual(picked["id"], "vizipvoice:ZZZ")

    def test_default_fallback_when_lang_missing_from_pool(self):
        # Registry whose voices lack 'vi' entirely but defaults point at a voice
        # that exists — actually defaults must resolve inside voices; simulate a
        # registry where the default voice IS in the pool under another lang.
        reg = {
            "schema": "vinext-voice.registry/1",
            "engines": {},
            "defaults": {"vi": "kokoro:af_heart"},
            "voices": [REGISTRY["voices"][3]],  # af_heart, en-US
        }
        picked = pick_voice(reg, lang="vi")
        self.assertEqual(picked["id"], "kokoro:af_heart")

    def test_broken_default_raises(self):
        reg = {
            "schema": "vinext-voice.registry/1",
            "engines": {},
            "defaults": {"vi": "nope:missing"},
            "voices": [REGISTRY["voices"][3]],
        }
        with self.assertRaises(LookupError):
            pick_voice(reg, lang="vi")


class TestListVoices(unittest.TestCase):
    def test_filters(self):
        vi_females = list_voices(REGISTRY, lang="vi", gender="female")
        self.assertEqual(
            [e["id"] for e in vi_females],
            ["vieneu-turbo:Trúc Ly", "vieneu-turbo:Thục Đoan"],
        )

    def test_lang_prefix_filter(self):
        en = list_voices(REGISTRY, lang="en")
        self.assertEqual(len(en), 2)


if __name__ == "__main__":
    unittest.main()
