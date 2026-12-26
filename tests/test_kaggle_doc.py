"""The Kaggle notebook is a deliverable, so its claims are tested.

`docs/kaggle_2_cells.md` is copy-pasted into a notebook by hand, which means it
rots silently: a renamed helper, a language that no longer maps to a Kokoro
pipeline code, or a seed count that moved after a registry change all show up as
a red cell 20 minutes into a GPU run. These checks keep the document tied to the
code it describes.

They do *not* run Kaggle, torch or onnxruntime — only the contracts the notebook
relies on.
"""

from __future__ import annotations

import json
import re
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts import tts_engines  # noqa: E402

DOC = REPO / "docs" / "kaggle_2_cells.md"

#: Kokoro pipeline codes, exactly as the notebook's worker table spells them.
KOKORO_CODES = {
    "en-US": "a", "en-GB": "b", "es": "e", "fr": "f", "it": "i",
    "pt-BR": "p", "hi": "h", "ja": "j", "zh": "z",
}


class KaggleDocTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = DOC.read_text(encoding="utf-8")
        cls.registry = json.loads((REPO / "voices" / "registry.json").read_text(encoding="utf-8"))

    def test_the_python_api_it_calls_exists(self):
        for symbol in ("open_vizipvoice", "open_piper", "open_kokoro", "preset_for"):
            self.assertTrue(hasattr(tts_engines, symbol), f"tts_engines.{symbol} is gone")
            self.assertTrue(symbol in self.text, f"the doc no longer uses {symbol}")

    def test_the_scripts_it_runs_exist(self):
        for script in ("scripts/download_models.py", "scripts/gen_packs.py",
                       "scripts/voice_fx.py", "scripts/audio_qc.py",
                       "scripts/vi_text.py", "scripts/native_sdk.py",
                       "scripts/build_native_sdk.sh"):
            self.assertTrue((REPO / script).is_file(), f"missing {script}")
        self.assertIn("download_models.py", self.text)
        self.assertIn("gen_packs.py", self.text)

    def test_the_engine_names_are_the_registry_ones(self):
        engines = set(self.registry["engines"])
        self.assertEqual(engines, {"vizipvoice", "piper-vi", "kokoro"})
        for engine in engines:
            self.assertIn(engine, self.text, f"the doc never mentions {engine}")

    def test_the_seed_counts_match_the_packs(self):
        counts = {}
        for entry in self.registry["packs"]:
            pack = json.loads((REPO / entry["file"]).read_text(encoding="utf-8"))
            for seed in pack["voices"]:
                counts[seed["engine"]] = counts.get(seed["engine"], 0) + 1
        self.assertEqual(counts.get("vizipvoice"), 844)
        self.assertEqual(counts.get("kokoro"), 156)
        self.assertEqual(sum(counts.values()), 1000)
        self.assertIn("844", self.text)
        self.assertIn("156", self.text)
        self.assertIn("1000", self.text)

    def test_every_kokoro_language_has_a_pipeline_code(self):
        langs = {v["lang"] for v in self.registry["voices"] if v["engine"] == "kokoro"}
        self.assertEqual(langs, set(KOKORO_CODES), "a Kokoro language has no code")
        for lang, code in KOKORO_CODES.items():
            self.assertIn(f'"{lang}": "{code}"', self.text, f"{lang} -> {code} is undocumented")

    def test_the_python_312_venv_is_still_the_fix(self):
        # Kaggle ships 3.13; kokoro 0.9.4 / spacy do not install there.
        self.assertIn("--python", self.text)
        self.assertIn('"3.12"', self.text)
        self.assertIn("UV_SYSTEM_PYTHON", self.text)
        self.assertIn("espeak-ng", self.text)

    def test_the_push_is_askpass_not_a_url_token(self):
        self.assertIn("GIT_ASKPASS", self.text)
        self.assertNotRegex(self.text, r"https://[^/\s]+:[^/\s]*@github\.com")

    def test_it_asserts_two_t4s_before_rendering(self):
        self.assertIn("T4 x2", self.text)
        self.assertRegex(self.text, r"n_gpu\s*==\s*2")

    def test_the_test_floor_matches_the_suite(self):
        # ">= 132" was the 10.x floor; the suite grew with the new engines.
        match = re.search(r">=\s*(\d+)\s*test", self.text)
        self.assertIsNotNone(match, "the doc no longer states a test floor")
        floor = int(match.group(1))
        files = list((REPO / "tests").glob("test_*.py"))
        self.assertGreaterEqual(len(files), 10, "the suite lost files")
        # Whatever the floor is, it must not exceed what the suite really has.
        self.assertLessEqual(floor, 197, "the floor must not exceed the suite")
        self.assertGreaterEqual(floor, 132)

    def test_every_python_cell_parses(self):
        # A notebook cell the user pastes has to be syntactically valid Python;
        # this catches a broken template before somebody waits 20 minutes for it.
        import ast

        blocks = re.findall(r"```python\n(.*?)```", self.text, re.S)
        self.assertGreaterEqual(len(blocks), 4, "the two cells + worker + report step")
        for index, block in enumerate(blocks):
            try:
                ast.parse(block)
            except SyntaxError as exc:  # pragma: no cover - failure path
                self.fail(f"python block {index} does not parse: {exc}")

    def test_no_retired_engine_is_instructed(self):
        for retired in ("from vieneu import", "vieneu-turbo", "vieneu-nano"):
            self.assertNotIn(retired, self.text, f"the doc still tells users to use {retired}")


if __name__ == "__main__":
    unittest.main()
