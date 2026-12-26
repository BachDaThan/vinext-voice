"""Integrity + license-guard tests for the committed voices/registry.json.

This is the automated form of "nhớ coi giấy phép": the registry may only ever
carry license-clean engines, and every entry must satisfy the schema the router
and (later) the Android TTS engine rely on.

Run from the repo root:  python -m unittest discover -s tests -v
"""

from __future__ import annotations

import json
import re
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from router.router import load_registry, pick_voice  # noqa: E402

# Licenses allowed in the registry. CC-BY-4.0 enters only with attribution
# obligations (e.g. the VIVOS corpus behind Piper vivos, phase 2). CC-BY-NC /
# AGPL / personal-use
# licenses are forbidden — see LICENSES.md §Excluded.
ALLOWED_LICENSES = {"Apache-2.0", "MIT", "CC-BY-4.0"}

# Repos known to be license-unsafe for this package (see LICENSES.md §Excluded).
BANNED_REPOS = {
    "pnnbao-ump/VieNeu-TTS-0.3B",       # CC-BY-NC-4.0 (GGUF quant)
    "pnnbao-ump/VieNeu-TTS-0.3B-q4-gguf",
    "facebook/mms-tts",                  # CC-BY-NC-4.0
}

BANNED_LICENSES = {"CC-BY-NC-4.0", "CC-BY-NC-SA-4.0", "AGPL-3.0", "SSPL-1.0"}

REQUIRED_FIELDS = ("id", "engine", "name", "voice", "lang", "gender", "license")


class _RegistryCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.registry = load_registry()


class TestRegistrySchema(_RegistryCase):
    def test_schema_version(self):
        self.assertEqual(self.registry["schema"], "vinext-voice.registry/1")

    def test_voices_nonempty(self):
        self.assertGreater(len(self.registry["voices"]), 0)

    def test_required_fields_and_types(self):
        for entry in self.registry["voices"]:
            vid = entry.get("id", "<missing id>")
            for field in REQUIRED_FIELDS:
                self.assertIn(field, entry, f"{vid}: missing {field}")
            self.assertIsInstance(entry["id"], str)
            self.assertIn(entry["gender"], ("male", "female"))
            # age is schema-ready but may be null until character voices land
            self.assertTrue(entry.get("age") is None or isinstance(entry["age"], str))

    def test_unique_ids(self):
        ids = [e["id"] for e in self.registry["voices"]]
        self.assertEqual(len(ids), len(set(ids)), "duplicate voice ids")

    def test_every_engine_declared_with_allowed_license(self):
        engines = self.registry["engines"]
        for key, meta in engines.items():
            self.assertIn(meta.get("license"), ALLOWED_LICENSES,
                          f"engine {key}: license {meta.get('license')!r} not allowed")
            self.assertNotIn(meta.get("repo", ""), BANNED_REPOS)
        for entry in self.registry["voices"]:
            self.assertIn(entry["engine"], engines, f"{entry['id']}: unknown engine")

    def test_no_banned_licenses_anywhere(self):
        blob = json.dumps(self.registry, ensure_ascii=False)
        for banned in BANNED_LICENSES | BANNED_REPOS:
            self.assertNotIn(banned, blob, f"banned reference found: {banned}")

    def test_voice_licenses_allowed(self):
        for entry in self.registry["voices"]:
            self.assertIn(entry["license"], ALLOWED_LICENSES,
                          f"{entry['id']}: {entry['license']!r}")

    def test_defaults_resolve(self):
        for lang, voice_id in self.registry["defaults"].items():
            self.assertIn(voice_id, {e["id"] for e in self.registry["voices"]},
                          f"default for {lang!r} points at missing voice {voice_id!r}")

    def test_lang_tag_format(self):
        for entry in self.registry["voices"]:
            self.assertRegex(entry["lang"], r"^[a-z]{2,3}(-[A-Za-z0-9]{2,8})*$",
                             f"{entry['id']}: bad lang tag {entry['lang']!r}")

    def test_japanese_and_chinese_present(self):
        # Anime requirement: Kokoro Japanese presets must ship in the registry.
        langs = {e["lang"] for e in self.registry["voices"]}
        self.assertIn("ja", langs, "missing Japanese voices")
        self.assertIn("zh", langs, "missing Chinese voices")
        ja = [e for e in self.registry["voices"] if e["lang"] == "ja"]
        self.assertGreaterEqual(len(ja), 5)
        self.assertTrue(all(e["gender"] in ("male", "female") for e in ja))

    def test_bundled_kokoro_ref_is_complete(self):
        # The bundled reference must cover the official 54 Kokoro v1.0 voices
        # (hexgrad/kokoro kokoro.js/voices/*.bin), including ja + zh.
        ref_path = REPO / "voices" / "ref_kokoro_voices.json"
        ref = json.loads(ref_path.read_text(encoding="utf-8"))
        voices = ref["voices"]
        self.assertEqual(len(voices), 54, "official Kokoro v1.0 has 54 voices")
        ja = [k for k, v in voices.items() if v["lang"] == "ja"]
        zh = [k for k, v in voices.items() if v["lang"] == "zh"]
        self.assertEqual(len(ja), 5)
        self.assertEqual(len(zh), 8)
        self.assertEqual(ref["default"]["en"], "af_heart")
        for vid, meta in voices.items():
            self.assertRegex(vid, r"^[a-z]{2}_[a-z0-9]+$")
            self.assertIn(meta["gender"], ("male", "female"))

    def test_ids_are_namespaced(self):
        for entry in self.registry["voices"]:
            self.assertTrue(entry["id"].startswith(entry["engine"] + ":"),
                            f"{entry['id']}: not namespaced by engine")

    def test_registry_is_router_compatible(self):
        # The committed registry must satisfy real router calls end-to-end.
        vi = pick_voice(self.registry, lang="vi", gender="female", region="bac")
        self.assertEqual(vi["lang"], "vi")
        en = pick_voice(self.registry, lang="en")
        self.assertTrue(en["lang"].startswith("en"))


class TestRegistryGeneratorOutput(_RegistryCase):
    """gen_registry.py output must be stable/deterministic (no timestamps)."""

    def test_no_generated_timestamp_fields(self):
        blob = json.dumps(self.registry)
        self.assertNotIn("generated_at", blob)
        self.assertNotIn("timestamp", blob)

    def test_voices_sorted_deterministically(self):
        ids = [e["id"] for e in self.registry["voices"]]
        # Sorted by (engine, id) — generator guarantees a stable order.
        engines_order = sorted({i.split(":")[0] for i in ids})
        seen = [i.split(":")[0] for i in ids]
        self.assertEqual(seen, sorted(seen, key=engines_order.index))
        for engine in engines_order:
            group = [i for i in ids if i.startswith(engine + ":")]
            self.assertEqual(group, sorted(group), f"{engine} voices not sorted")


if __name__ == "__main__":
    unittest.main()


class TestAndroidAssetSync(unittest.TestCase):
    """android/ ships byte-identical copies of the data the Kotlin code uses.

    scripts/gen_android_assets.py syncs the registry and generates the G2P
    table; these tests fail loudly when someone edits voices/registry.json
    (or regenerates assets) on only one side.
    """

    def test_the_apk_contains_the_notice(self):
        self.assertEqual(
            (REPO / "NOTICE").read_bytes(),
            (REPO / "android/app/src/main/assets/NOTICE.txt").read_bytes(),
            "copy NOTICE to android/app/src/main/assets/NOTICE.txt",
        )

    def test_android_registry_asset_is_byte_identical(self):
        src = REPO / "voices" / "registry.json"
        dst = (REPO / "android" / "app" / "src" / "main" / "assets"
               / "voices" / "registry.json")
        self.assertTrue(dst.is_file(),
                        f"missing android asset: {dst} (run scripts/gen_android_assets.py)")
        self.assertEqual(src.read_bytes(), dst.read_bytes())

    def test_android_g2p_asset_is_a_real_table(self):
        import gzip
        gz = (REPO / "android" / "app" / "src" / "main" / "assets"
              / "g2p" / "vi_syllables.json.gz")
        self.assertTrue(gz.is_file(),
                        f"missing g2p asset: {gz} (run scripts/gen_android_assets.py)")
        with gzip.open(gz, "rt", encoding="utf-8") as fh:
            table = json.load(fh)
        self.assertGreater(len(table), 10_000)
        self.assertIn("chào", table)
        # sample value shape: IPA-ish with a tone digit for the sắc reading
        self.assertTrue(table["chào"])
