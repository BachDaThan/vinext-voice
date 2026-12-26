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

from scripts.gen_packs import (  # noqa: E402
    APP_REGISTRY_PATH,
    PACK_ORDER,
    PACKS,
    build_packs,
    nearest_twins,
    pack_index,
)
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
    def test_packs_and_counts(self):
        docs = _load_all()
        self.assertEqual(len(docs), 14)
        self.assertEqual(
            {p.name for p in PACKS_DIR.glob("pack_*.json")},
            {f"{f}.json" for f, _, _ in PACK_ORDER},
        )
        total = 0
        for pack_id, count, doc in docs:
            self.assertEqual(doc["schema"], "vinext-voice.pack/1")
            self.assertEqual(doc["id"], pack_id)
            self.assertEqual(doc["count"], count)
            self.assertEqual(len(doc["voices"]), count)
            total += count
        self.assertEqual(total, 1000)

    def test_packs_stay_light(self):
        for file_id, _, _ in PACK_ORDER:
            size = (PACKS_DIR / f"{file_id}.json").stat().st_size
            self.assertLess(size, 64 * 1024, file_id)

    def test_the_first_packs_keep_their_files(self):
        """App 0.3.0 downloads these names from main."""
        self.assertEqual(
            [(f, p) for f, p, _ in PACK_ORDER[:6]],
            [("pack_1", "pack_daily"), ("pack_2", "pack_anime"), ("pack_3", "pack_xianxia"),
             ("pack_4", "pack_system"), ("pack_5", "pack_monster"), ("pack_6", "pack_intl")],
        )

    def test_ids_unique_across_universe(self):
        ids = []
        for _, _, doc in _load_all():
            ids.extend(v["id"] for v in doc["voices"])
        self.assertEqual(len(ids), len(set(ids)), "duplicate pack voice ids")
        names = [v["name"] for _, _, doc in _load_all() for v in doc["voices"]]
        self.assertEqual(len(names), len(set(names)), "duplicate names")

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
        self.assertEqual(index, pack_index([doc for _, _, doc in _load_all()]))
        self.assertEqual(
            APP_REGISTRY_PATH.read_bytes(), (REPO / "voices" / "registry.json").read_bytes(),
            "the app has another registry",
        )
        for entry in index:
            self.assertEqual(entry["license"], "MIT")
            path = REPO / entry["file"]
            self.assertTrue(path.is_file(), path)
            with open(path, encoding="utf-8") as fh:
                doc = json.load(fh)
            self.assertEqual(doc["id"], entry["id"])
            self.assertEqual(doc["count"], entry["count"])

    def test_licenses_allowed(self):
        for _, _, doc in _load_all():
            self.assertIn(doc["license"], ("MIT", "Apache-2.0"))
            for eng in doc["base_engines"]:
                # Only the commercial-use-clean engines may appear (LICENSES.md).
                self.assertIn(eng, ("vizipvoice", "piper-vi", "kokoro"), eng)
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
                self.assertEqual(v.get("region"), base["region"], v["id"])
                checked += 1
        self.assertEqual(checked, 1000)

    def test_every_speaker_is_used(self):
        used = {(v["engine"], v["base_voice"]) for _, _, doc in _load_all() for v in doc["voices"]}
        self.assertEqual(used, set(self.by_voice))

    def test_seeds_fit_their_archetype(self):
        """A loli is a high female voice, a Northern pack has Northerners."""
        for pack, (_, _, doc) in zip(PACKS, _load_all()):
            styles = {a.style: a for a in pack.archetypes}
            self.assertEqual({v["style"] for v in doc["voices"]}, set(styles), pack.id)
            for v in doc["voices"]:
                a = styles[v["style"]]
                self.assertIn(v["lang"], pack.langs, v["id"])
                if pack.regions:
                    self.assertIn(v["region"], pack.regions, v["id"])
                if a.gender:
                    self.assertEqual(v["gender"], a.gender, v["id"])
                box = {"pitch_st": a.pitch, "speed": a.speed, "brightness_db": a.bright, "reverb_mix": a.reverb}
                for key, (lo, hi) in box.items():
                    self.assertTrue(lo <= v["dsp"][key] <= hi, (v["id"], key))

    def test_no_two_seeds_of_a_speaker_sound_alike(self):
        """In just-noticeable units, the untouched voice included."""
        self.assertGreater(float(nearest_twins([d for _, _, d in _load_all()]).min()), 2.0)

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
        for bad in (float("nan"), float("inf"), "abc", [1]):
            with self.assertRaises(ValueError):
                clamp_seed({"speed": bad})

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

    def test_every_seed_survives_every_signal(self):
        """Peak <= 0.999 and no NaN: 1000 seeds, each on one of the nastiest
        signals a model could produce."""
        import numpy as np

        rng = np.random.default_rng(7)
        n = 6000
        t = np.arange(n) / 24000
        broken = 0.8 * np.sin(2 * np.pi * 150 * t)
        broken[1000:1010] = np.nan
        broken[2000], broken[3000] = np.inf, -np.inf
        click = np.zeros(n)
        click[n // 2] = 1.0
        signals = {
            "square at full scale": np.sign(np.sin(2 * np.pi * 95 * t)),
            "far over full scale": 40 * np.sin(2 * np.pi * 3100 * t),
            "white noise": rng.uniform(-1, 1, n),
            "NaN and infinity": broken,
            "silence": np.zeros(n),
            "one click": click,
            "constant": np.ones(n),
            "very short": rng.uniform(-1, 1, 7),
        }
        checked = 0
        for k, v in enumerate(v for _, _, doc in _load_all() for v in doc["voices"]):
            # Every signal meets every archetype: they cycle with 4 or 5.
            name = list(signals)[(k + k // 8) % len(signals)]
            y = apply_dsp_seed(signals[name], (24000, 48000)[k % 2], v["dsp"])
            self.assertTrue(np.isfinite(y).all(), (v["id"], name))
            self.assertGreater(y.size, 0, (v["id"], name))
            self.assertLessEqual(float(np.abs(y).max()), 0.999, (v["id"], name))
            checked += 1
        self.assertEqual(checked, 1000)

    def test_no_audio_stays_no_audio(self):
        import numpy as np

        for radio in (False, True):
            seed = {"pitch_st": 6, "speed": 0.8, "brightness_db": 6, "reverb_mix": 0.45, "radio": radio}
            self.assertEqual(apply_dsp_seed(np.zeros(0), 24000, seed).size, 0)

    def test_identity_seed_is_bit_faithful(self):
        import numpy as np

        x = np.linspace(-0.5, 0.5, 4800)
        y = apply_dsp_seed(x, 24000, {})
        np.testing.assert_array_equal(y, x)


class DeterminismTest(unittest.TestCase):
    def test_rebuild_matches_committed_bytes(self):
        with open(REPO / "voices" / "registry.json", encoding="utf-8") as fh:
            reg = json.load(fh)
        for doc in build_packs(reg):
            text = json.dumps(doc, ensure_ascii=False, indent=1) + "\n"
            committed = (PACKS_DIR / doc["file"]).read_text(encoding="utf-8")
            self.assertEqual(text, committed, doc["id"])


if __name__ == "__main__":
    unittest.main()
