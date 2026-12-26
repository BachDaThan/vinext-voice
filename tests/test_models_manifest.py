"""The pinned model catalogue must be true, and the Kotlin twin must match.

`voices/model_manifest.json` is what the app installs from: a wrong size, a
wrong hash or a file that should have been excluded is a production incident
(the download fails closed and the user sees "model lỗi"). These tests are the
automated form of "kiểm tra lại số liệu":

* the two ViZipVoice INT8 files are the exact ones the user pinned, and the
  quantize-twice duplicates are excluded;
* the Vocos 24 kHz vocoder is present with the SHA-256 published in the GitHub
  release metadata (independent of HuggingFace being reachable);
* the Piper Vietnamese voice points at the official `rhasspy/piper-voices`
  path;
* `EnginePins.kt` carries the same numbers (parsed out of the Kotlin source, so
  drift between the two sides fails CI);
* `scripts/download_models.py` refuses a file whose hash is not pinned.
"""

from __future__ import annotations

import json
import re
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts import model_manifest  # noqa: E402

KOTLIN = (REPO / "android" / "app" / "src" / "main" / "java" / "com" / "vinext" /
          "voice" / "EnginePins.kt")

VOCOS_SHA256 = "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0"


class ManifestSchemaTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = model_manifest.load()

    def test_engines_are_the_three_offered(self):
        self.assertEqual(set(self.doc["engines"]), {"vizipvoice", "piper-vi", "kokoro"})
        self.assertEqual(set(model_manifest.ENGINES), set(self.doc["engines"]))

    def test_licenses_and_rates(self):
        expected = {
            "vizipvoice": ("Apache-2.0", 24000),
            "piper-vi": ("MIT", 16000),
            "kokoro": ("Apache-2.0", 24000),
        }
        for name, (license_, rate) in expected.items():
            meta = model_manifest.engine(self.doc, name)
            self.assertEqual(meta["license"], license_)
            self.assertEqual(meta["sample_rate"], rate, name)
            self.assertIn(meta["license"], model_manifest.ALLOWED_LICENSES)

    def test_no_banned_license_strings(self):
        blob = json.dumps(self.doc, ensure_ascii=False)
        for banned in ("CC-BY-NC", "AGPL", "SSPL", "GPL-3", "CPML"):
            self.assertNotIn(banned, blob, banned)

    def test_sizes_and_hashes_are_plausible(self):
        for name, meta in self.doc["engines"].items():
            for entry in model_manifest.files(meta):
                size = entry.get("size")
                if size is not None:
                    self.assertIsInstance(size, int, f"{name}/{entry['path']}")
                    self.assertGreater(size, 0, f"{name}/{entry['path']}")
                sha = entry.get("sha256")
                if sha is not None:
                    self.assertRegex(sha, r"^[0-9a-f]{64}$", f"{name}/{entry['path']}")


class VizipvoiceCatalogueTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.meta = model_manifest.engine(model_manifest.load(), "vizipvoice")

    def test_exact_int8_file_set(self):
        paths = {f["path"] for f in self.meta["files"]}
        self.assertEqual(paths, {
            "text_encoder.int8.onnx",
            "fm_decoder.int8.onnx",
            "tokens.txt",
            "config.json",
            "voices",
        })
        # The package ships no model.json; a pin for it 404s the whole download.
        self.assertNotIn("model.json", paths)

    def test_reported_sizes(self):
        by_path = {f["path"]: f for f in self.meta["files"]}
        self.assertEqual(by_path["text_encoder.int8.onnx"]["size"], 5_317_497)
        self.assertEqual(by_path["fm_decoder.int8.onnx"]["size"], 123_759_585)
        self.assertEqual(by_path["tokens.txt"]["size"], 1_600)
        self.assertEqual(by_path["config.json"]["size"], 1_463)

    def test_hashes_verified_against_the_repository(self):
        # Owner-verified digests of the two graphs. tokens.txt/config.json stay
        # unpinned on purpose: the digests supplied for them were 63 hex
        # characters, which is not a SHA-256, and nothing may be invented here.
        by_path = {f["path"]: f for f in self.meta["files"]}
        self.assertEqual(
            by_path["text_encoder.int8.onnx"]["sha256"],
            "9b5edb50da67a5089a5e26af368d3919e914a2b1e3e42ba5fa6d0bbc12aa3026")
        self.assertEqual(
            by_path["fm_decoder.int8.onnx"]["sha256"],
            "0cd3c6b3d34681d7b3b4e00bffb6cd5bbfecefeffc3b7b3204d1b36b339d68f7")
        self.assertIsNone(by_path["tokens.txt"]["sha256"])
        self.assertIsNone(by_path["config.json"]["sha256"])

    def test_presets_live_in_voices_not_prompts(self):
        # The 30 reference clips are `voices/<name>.wav` (+ .txt). A `prompts/`
        # pin was the wrong guess: the directory does not exist there.
        self.assertEqual(self.meta["voices_dir"], "voices")
        blob = json.dumps(self.meta, ensure_ascii=False)
        self.assertNotIn("prompts/", blob)
        voices = [f for f in self.meta["files"] if f["path"] == "voices"]
        self.assertEqual(len(voices), 1, "the preset directory pin is missing")

    def test_duplicate_quantized_files_are_excluded(self):
        excluded = set(model_manifest.excluded_paths(self.meta))
        self.assertEqual(excluded, {"text_encoder_int8.int8.onnx",
                                    "fm_decoder_int8.int8.onnx"})
        paths = {f["path"] for f in self.meta["files"]}
        self.assertFalse(excluded & paths, "an excluded file leaked into files")

    def test_vocoder_is_pinned_with_a_real_hash(self):
        vocoder = [f for f in self.meta["support"] if f["role"] == "vocoder"]
        self.assertEqual(len(vocoder), 1)
        self.assertEqual(vocoder[0]["path"], "vocos_24khz.onnx")
        self.assertEqual(vocoder[0]["sha256"], VOCOS_SHA256)
        self.assertEqual(vocoder[0]["size"], 54_157_409)
        self.assertEqual(vocoder[0]["license"], "MIT")
        self.assertTrue(vocoder[0]["url"].startswith("https://github.com/"))

    def test_clone_window_and_voice_count(self):
        self.assertEqual(self.meta["voice_count"], 30)
        self.assertEqual(self.meta["clone"]["min_seconds"], 3)
        self.assertEqual(self.meta["clone"]["max_seconds"], 8)
        self.assertEqual(self.meta["sample_rate"], 24000)

    def test_upstream_credits_present(self):
        blob = " ".join(self.meta["upstream"])
        for credit in ("contextboxai/ViZipvoice", "k2-fsa/ZipVoice",
                       "charactr/vocos-mel-24khz"):
            self.assertIn(credit, blob)


class PiperCatalogueTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.meta = model_manifest.engine(model_manifest.load(), "piper-vi")

    def test_official_paths(self):
        # `rhasspy/piper-voices` has no vi/vi_VN/vais1000/medium: that path
        # 404'd on the phone ("Đang tải... ? / ?"). The Vietnamese voice the
        # repo really ships is vivos/x_low, a 16 kHz VITS.
        paths = [f["path"] for f in self.meta["files"]]
        self.assertEqual(paths, [
            "vi/vi_VN/vivos/x_low/vi_VN-vivos-x_low.onnx",
            "vi/vi_VN/vivos/x_low/vi_VN-vivos-x_low.onnx.json",
        ])
        self.assertEqual(self.meta["repo"], "rhasspy/piper-voices")
        self.assertEqual(self.meta["voice"], "vivos")
        self.assertEqual(self.meta["sample_rate"], 16000)

    def test_unweighed_files_stay_null(self):
        # A size nobody measured must stay null: the Hub listing supplies it at
        # download time, and ModelStore then reports real progress instead of
        # "? / ?".
        for entry in self.meta["files"]:
            self.assertIsNone(entry["size"], entry["path"])
            self.assertIsNone(entry["sha256"], entry["path"])

    def test_single_voice(self):
        self.assertEqual(self.meta["voice_count"], 1)
        self.assertEqual(self.meta["model_type"], "vits")


class EnginePinsParityTest(unittest.TestCase):
    """EnginePins.kt and model_manifest.json must carry the same numbers."""

    @classmethod
    def setUpClass(cls):
        cls.src = KOTLIN.read_text(encoding="utf-8")
        cls.doc = model_manifest.load()
        cls.registry = json.loads(
            (REPO / "voices" / "registry.json").read_text(encoding="utf-8"))

    def test_piper_path_and_rate_match_the_registry(self):
        # One download, three places that must agree: the Kotlin pins, the
        # manifest and registry.engines. A mismatch is a 404 on the phone.
        piper = self.registry["engines"]["piper-vi"]
        self.assertEqual(piper["model_path"], "vi/vi_VN/vivos/x_low/vi_VN-vivos-x_low.onnx")
        self.assertEqual(piper["sample_rate"], 16000)
        self.assertEqual(piper["default_voice"], "vivos")
        self.assertIn(f'Pinned("{piper["model_path"]}"', self.src)
        self.assertIn("sampleRate = 16_000", self.src)

    def test_no_pin_points_at_a_prompts_directory(self):
        # The package calls them `voices/`; `prompts/` was a wrong guess and a
        # pin for it would 404 before a single preset arrives. Check the pinned
        # paths, not the prose that explains them.
        pinned = re.findall(r'Pinned\(\s*"([^"]+)"', self.src)
        self.assertTrue(pinned, "EnginePins.kt lost its pins")
        for path in pinned:
            self.assertNotIn("prompts", path, path)
        listed = [entry["path"] for meta in self.doc["engines"].values()
                  for entry in model_manifest.files(meta)]
        self.assertTrue(listed)
        for path in listed:
            self.assertNotIn("prompts", path, path)

    def test_kotlin_pins_the_same_sizes(self):
        for engine_id, meta in self.doc["engines"].items():
            for entry in model_manifest.files(meta):
                if entry.get("size") is None:
                    continue
                name = entry["path"].split("/")[-1]
                # "text_encoder.int8.onnx", "text_encoder", 5_317_497L, null
                pattern = re.compile(
                    re.escape(name) + r'"[^)]*?([0-9][0-9_]*)L', re.S)
                match = pattern.search(self.src)
                self.assertIsNotNone(match, f"{engine_id}/{name} missing from EnginePins.kt")
                self.assertEqual(int(match.group(1).replace("_", "")), entry["size"],
                                 f"{engine_id}/{name}")

    def test_kotlin_pins_the_vocoder_hash(self):
        self.assertIn(VOCOS_SHA256, self.src)

    def test_kotlin_excludes_the_duplicates(self):
        for path in ("text_encoder_int8.int8.onnx", "fm_decoder_int8.int8.onnx"):
            self.assertIn(path, self.src)

    def test_kotlin_declares_the_same_licenses(self):
        for engine_id, meta in self.doc["engines"].items():
            self.assertIn(f'id = "{engine_id}"', self.src, engine_id)
            self.assertIn(f'license = "{meta["license"]}"', self.src, engine_id)

    def test_kotlin_has_no_anchor_for_the_retired_engines(self):
        # The two slow engines must not come back by accident.
        for legacy in ('id = "vieneu-turbo"', 'id = "vieneu-nano"'):
            self.assertNotIn(legacy, self.src)


class DownloadGuardTest(unittest.TestCase):
    """A file without a pinned hash is refused unless explicitly allowed."""

    def _entry(self, **kw):
        base = {"path": "x.onnx", "role": "model", "size": 4, "sha256": None}
        base.update(kw)
        return base

    def test_unpinned_hash_is_refused(self):
        import tempfile

        with tempfile.NamedTemporaryFile(suffix=".onnx") as fh:
            fh.write(b"abcd")
            fh.flush()
            path = Path(fh.name)
            problems = model_manifest.check_file(path, self._entry())
            self.assertEqual(len(problems), 1)
            self.assertIn("sha256 not pinned", problems[0])
            self.assertEqual(
                model_manifest.check_file(path, self._entry(), allow_unverified=True), [])

    def test_wrong_size_is_reported(self):
        import tempfile

        with tempfile.NamedTemporaryFile(suffix=".onnx") as fh:
            fh.write(b"abcd")
            fh.flush()
            problems = model_manifest.check_file(Path(fh.name),
                                                 self._entry(size=8), allow_unverified=True)
            self.assertEqual(len(problems), 1)
            self.assertIn("manifest says 8 B", problems[0])

    def test_wrong_hash_is_reported(self):
        import hashlib
        import tempfile

        with tempfile.NamedTemporaryFile(suffix=".onnx") as fh:
            fh.write(b"abcd")
            fh.flush()
            good = hashlib.sha256(b"abcd").hexdigest()
            self.assertEqual(model_manifest.check_file(
                Path(fh.name), self._entry(sha256=good)), [])
            bad = "0" * 64
            problems = model_manifest.check_file(Path(fh.name), self._entry(sha256=bad))
            self.assertEqual(len(problems), 1)
            self.assertIn("!=", problems[0])


if __name__ == "__main__":
    unittest.main()
