"""``voices/ota_manifest.json`` is what phones install from: it must be exact.

Unlike a model weight, everything this manifest lists lives in this repository,
so the sizes and hashes are checkable here and now. The Android updater refuses
anything that does not match, which means a stale manifest silently disables the
OTA feature — the failure mode tested below.
"""

from __future__ import annotations

import hashlib
import json
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

from scripts import gen_ota_manifest as gen  # noqa: E402

MANIFEST = REPO / "voices" / "ota_manifest.json"
BANNED = (".so", ".dex", ".apk", ".jar", ".aar", ".zip", ".bin")


class OtaManifestTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = json.loads(MANIFEST.read_text(encoding="utf-8"))
        cls.files = cls.doc["files"]

    def test_schema_and_shape(self):
        self.assertEqual(self.doc["schema"], "vinext-voice.ota/1")
        self.assertEqual(set(self.doc), {"schema", "files"})
        paths = [f["path"] for f in self.files]
        self.assertEqual(len(paths), len(set(paths)), "duplicate paths")

    def test_only_data_is_offered(self):
        allowed_prefixes = ("voices/registry.json", "voices/packs/", "voices/dictionary")
        for entry in self.files:
            path = entry["path"]
            self.assertFalse(path.startswith("/"), path)
            self.assertNotIn("..", path)
            self.assertTrue(path.endswith((".json", ".vndelta")), path)
            self.assertFalse(path.lower().endswith(BANNED), path)
            self.assertTrue(path.startswith(allowed_prefixes), path)

    def test_every_entry_matches_the_file(self):
        for entry in self.files:
            path = REPO / entry["path"]
            self.assertTrue(path.is_file(), entry["path"])
            data = path.read_bytes()
            self.assertEqual(entry["bytes"], len(data), entry["path"])
            self.assertEqual(entry["sha256"], hashlib.sha256(data).hexdigest(), entry["path"])
            self.assertRegex(entry["sha256"], r"^[0-9a-f]{64}$")

    def test_registry_and_all_fourteen_packs(self):
        kinds = [f["kind"] for f in self.files]
        self.assertEqual(kinds.count("registry"), 1)
        packs = [f for f in self.files if f["kind"] == "pack"]
        self.assertEqual(len(packs), 14)
        self.assertEqual(
            sorted(Path(f["path"]).name for f in packs),
            sorted(f"pack_{i}.json" for i in range(1, 15)),
        )
        registry = next(f for f in self.files if f["kind"] == "registry")
        self.assertEqual(registry["path"], "voices/registry.json")

    def test_payload_stays_inside_the_budget(self):
        total = sum(f["bytes"] for f in self.files)
        # MAX_PAYLOAD_BYTES = 4 MiB on the Android side.
        self.assertLess(total, 4 * 1024 * 1024)
        for entry in self.files:
            self.assertLessEqual(entry["bytes"], 2 * 1024 * 1024, entry["path"])

    def test_committed_manifest_is_current(self):
        self.assertEqual(json.loads(MANIFEST.read_text(encoding="utf-8")), gen.build(),
                         "run scripts/gen_ota_manifest.py")

    def test_a_dictionary_delta_is_never_listed_without_its_signature(self):
        delta = [f for f in self.files if f["kind"] == "dictionary"]
        if not delta:
            self.assertFalse(gen.DICTIONARY.exists(),
                             "a .vndelta on disk must be in the manifest")
            return
        self.assertEqual(len(delta), 1)
        self.assertIn("cert", delta[0])
        self.assertIn("public_key", delta[0])
        self.assertEqual(len(delta[0]["public_key"]), 64)  # 32-byte SLH-DSA key, hex

    def test_the_generator_refuses_code(self):
        fake = REPO / "voices" / "_test_payload.so"
        fake.write_bytes(b"\x7fELF not data")
        try:
            with self.assertRaises(SystemExit):
                gen.entry(fake, "registry")
        finally:
            fake.unlink()


if __name__ == "__main__":
    unittest.main()
