"""Universe voice packs — schema, licensing, registry cross-checks, and
disaster 3: extreme DSP seeds (Quái vật / Lão tổ / Hệ Thống) must render
inside SAFE_DSP_LIMITS without clipping or NaN.
"""
from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts.gen_packs import PACK_ORDER, build_pack  # noqa: E402
from scripts.voice_fx import (  # noqa: E402
    SAFE_DSP_LIMITS,
    apply_dsp_seed,
    clamp_seed,
)

PACKS_DIR = REPO / "voices" / "packs"


def _load_all():
    docs = []
    for file_id, pack_id, count in PACK_ORDER:
        path = PACKS_DIR / f"{file_id}.json"
        with open(path, encoding="utf-8") as fh:
            docs.append((pack_id, count, json.load(fh)))
    return docs


class VoicePackSchemaTest(unittest.TestCase):
    def test_six_packs_and_counts(self):
        docs = _load_all()
        self.assertEqual(len(docs), 6)
        total = 0
        for pack_id, count, doc in docs:
            self.assertEqual(doc["schema"], "vinext-voice.pack/1")
            self.assertEqual(doc["id"], pack_id)
            self.assertEqual(doc["count"], count)
            self.assertEqual(len(doc["voices"]), count)
            total += count
        self.assertGreaterEqual(total, 300, "300+ voices requirement")
        self.assertEqual(total, 320)

    def test_counts_per_pack(self):
        expect = dict((p, c) for _, p, c in PACK_ORDER)
        for pack_id, count, _ in _load_all():
            self.assertEqual(count, expect[pack_id])

    def test_ids_unique_across_universe(self):
        ids = []
        for _, _, doc in _load_all():
            ids.extend(v["id"] for v in doc["voices"])
        self.assertEqual(len(ids), len(set(ids)), "duplicate pack voice ids")

    def test_no_overlap_with_registry_voice_ids(self):
        with open(REPO / "voices" / "registry.json", encoding="utf-8") as fh:
            reg = json.load(fh)
        reg_ids = {v["id"] for v in reg["voices"]}
        for _, _, doc in _load_all():
            for v in doc["voices"]:
                self.assertNotIn(v["id"], reg_ids)

    def test_registry_packs_index_matches_files(self):
        with open(REPO / "voices" / "registry.json", encoding="utf-8") as fh:
            reg = json.load(fh)
        index = reg.get("packs")
        self.assertTrue(index, "registry must index the packs")
        self.assertEqual(len(index), 6)
        total = 0
        for entry in index:
            self.assertEqual(entry["license"], "MIT")
            path = REPO / entry["file"]
            self.assertTrue(path.is_file(), path)
            with open(path, encoding="utf-8") as fh:
                doc = json.load(fh)
            self.assertEqual(doc["id"], entry["id"])
            self.assertEqual(doc["count"], entry["count"])
            total += entry["count"]
        self.assertGreaterEqual(total, 300)

    def test_licenses_allowed(self):
        for _, _, doc in _load_all():
            self.assertIn(doc["license"], ("MIT", "Apache-2.0"))
            for eng in doc["base_engines"]:
                self.assertIn(eng, ("vieneu-turbo", "vieneu-nano", "kokoro"))
            blob = json.dumps(doc, ensure_ascii=False)
            for banned in ("CC-BY-NC", "AGPL", "CPML", "GPL-3"):
                self.assertNotIn(banned, blob)


class RegistryCrossCheckTest(unittest.TestCase):
    """Presentation metadata must agree with the real base voice."""

    @classmethod
    def setUpClass(cls):
        with open(REPO / "voices" / "registry.json", encoding="utf-8") as fh:
            reg = json.load(fh)
        cls.by_voice = {}
        for entry in reg["voices"]:
            cls.by_voice[(entry["engine"], entry["voice"])] = entry

    def test_gender_lang_engine_match_base(self):
        checked = 0
        for _, _, doc in _load_all():
            for v in doc["voices"]:
                key = (v["engine"], v["base_voice"])
                base = self.by_voice.get(key)
                self.assertIsNotNone(base, f"{v['id']}: unknown base {key}")
                self.assertEqual(v["gender"], base["gender"], v["id"])
                self.assertEqual(v["lang"], base["lang"], v["id"])
                checked += 1
        self.assertEqual(checked, 320)

    def test_demographics_present(self):
        for _, _, doc in _load_all():
            for v in doc["voices"]:
                self.assertIn(v["gender"], ("male", "female"))
                self.assertRegex(v["lang"], r"^[a-z]{2,3}(-[A-Za-z0-9]{2,8})*$")
                self.assertTrue(v["age"])
                self.assertTrue(v["name"])
                self.assertTrue(v["style"])


class DspSeedSafetyTest(unittest.TestCase):
    """Disaster 3: extreme seeds stay inside SAFE limits, render clean."""

    def test_all_seeds_clamp_within_limits(self):
        for _, _, doc in _load_all():
            for v in doc["voices"]:
                c = clamp_seed(v["dsp"])
                for key, (lo, hi) in SAFE_DSP_LIMITS.items():
                    self.assertGreaterEqual(c[key], lo, v["id"])
                    self.assertLessEqual(c[key], hi, v["id"])

    def test_clamp_bounds_and_unknown_key(self):
        c = clamp_seed({"pitch_st": -99, "speed": 99, "radio": 1})
        self.assertEqual(c["pitch_st"], SAFE_DSP_LIMITS["pitch_st"][0])
        self.assertEqual(c["speed"], SAFE_DSP_LIMITS["speed"][1])
        self.assertIs(c["radio"], True)
        with self.assertRaises(ValueError):
            clamp_seed({"formant_x": 3})

    def _extreme_seed(self, doc):
        # seed with the largest combined pitch excursion in the pack
        return max(
            doc["voices"],
            key=lambda v: abs(float(v["dsp"]["pitch_st"]))
            + float(v["dsp"]["reverb_mix"]),
        )["dsp"]

    def test_extreme_seeds_render_without_clipping(self):
        import numpy as np

        from scripts.audio_qc import render_with_qc

        sr = 24000
        t = np.arange(sr, dtype=np.float64) / sr
        base = 0.55 * np.sin(2 * np.pi * 220 * t) + 0.2 * np.sin(
            2 * np.pi * 330 * t,
        )
        for pack_id, _, doc in _load_all():
            seed = self._extreme_seed(doc)
            y = apply_dsp_seed(base, sr, seed)
            self.assertTrue(np.all(np.isfinite(y)), pack_id)
            peak = float(np.max(np.abs(y))) if y.size else 0.0
            self.assertLessEqual(peak, 0.999, f"{pack_id} clips at {peak}")
            healed, report = render_with_qc(
                lambda y=y: y, sr, expected_chars=30,
            )
            self.assertTrue(
                report.ok,
                f"{pack_id} QC failed: {report} (seed={seed})",
            )
            self.assertLessEqual(float(np.max(np.abs(healed))), 1.0)

    def test_radio_flagged_seeds_render(self):
        import numpy as np

        sr = 24000
        t = np.arange(sr, dtype=np.float64) / sr
        base = 0.5 * np.sin(2 * np.pi * 180 * t)
        seen_radio = 0
        for _, _, doc in _load_all():
            for v in doc["voices"]:
                if not v["dsp"]["radio"]:
                    continue
                seen_radio += 1
                y = apply_dsp_seed(base, sr, v["dsp"])
                self.assertTrue(np.all(np.isfinite(y)), v["id"])
                peak = float(np.max(np.abs(y))) if y.size else 0.0
                self.assertLessEqual(peak, 0.999, v["id"])
        self.assertGreater(seen_radio, 0, "system/monster radio seeds exist")

    def test_identity_seed_is_bit_faithful(self):
        import numpy as np

        x = np.linspace(-0.5, 0.5, 4800)
        y = apply_dsp_seed(x, 24000, {})
        np.testing.assert_array_equal(y, x)


class DeterminismTest(unittest.TestCase):
    def test_rebuild_matches_committed_bytes(self):
        with open(REPO / "voices" / "registry.json", encoding="utf-8") as fh:
            reg = json.load(fh)
        for file_id, pack_id, count in PACK_ORDER:
            rebuilt = build_pack(file_id, pack_id, count, reg)
            with open(PACKS_DIR / f"{file_id}.json", encoding="utf-8") as fh:
                committed = json.load(fh)
            self.assertEqual(rebuilt, committed, pack_id)


if __name__ == "__main__":
    unittest.main()
