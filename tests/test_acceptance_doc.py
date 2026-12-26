#!/usr/bin/env python3
"""docs/ACCEPTANCE_11.md must not describe a repo that no longer exists.

Only the numbers that are stable by contract are compared (87 voices, 14 packs,
1.000 seeds, 15 OTA files, the license of each engine). The test count in the
document is a snapshot, so it is checked as a *lower bound* instead — a suite
that grew is not a documentation bug, a suite that shrank is.
"""
from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
DOC = REPO / "docs" / "ACCEPTANCE_11.md"


class AcceptanceDocTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = DOC.read_text(encoding="utf-8")
        cls.registry = json.loads((REPO / "voices" / "registry.json").read_text(encoding="utf-8"))
        cls.ota = json.loads((REPO / "voices" / "ota_manifest.json").read_text(encoding="utf-8"))
        cls.manifest = json.loads(
            (REPO / "voices" / "model_manifest.json").read_text(encoding="utf-8"))

    def test_the_document_exists_and_names_the_seven_items(self):
        self.assertTrue(DOC.is_file())
        self.assertEqual(7, len(re.findall(r"^\| [1-7] \|", self.text, re.M)))

    def test_registry_numbers_are_the_real_ones(self):
        voices = self.registry["voices"]
        packs = self.registry["packs"]
        seeds = sum(p["count"] for p in packs)
        self.assertEqual(1000, seeds)
        self.assertEqual(14, len(packs))
        self.assertTrue(f"{len(voices)} giọng" in self.text, f"doc must say {len(voices)} giọng")
        self.assertTrue(f"{len(packs)} gói" in self.text)
        self.assertTrue(f"{seeds:,}".replace(",", ".") + " seed" in self.text)
        for engine in ("vizipvoice", "kokoro"):
            count = sum(1 for v in voices if v["engine"] == engine)
            self.assertTrue(f"{count} `{engine}`" in self.text, f"{engine} count is {count}")

    def test_defaults_are_still_the_documented_ones(self):
        self.assertEqual("vizipvoice:adam_bua", self.registry["defaults"]["vi"])
        self.assertTrue(self.registry["defaults"]["vi"] in self.text)

    def test_ota_manifest_size_matches(self):
        files = len(self.ota["files"])
        self.assertEqual(15, files)
        self.assertTrue(f"{files} file" in self.text)

    def test_engine_licenses_match_the_manifest(self):
        for engine, meta in self.manifest["engines"].items():
            self.assertTrue(meta["license"] in self.text, f"{engine} license is missing")

    def test_the_quoted_test_count_is_not_optimistic(self):
        match = re.search(r"Ran (\d+) tests", self.text)
        self.assertIsNotNone(match, "the document quotes no test run")
        claimed = int(match.group(1))
        found = 0
        for path in (REPO / "tests").glob("test_*.py"):
            found += len(re.findall(r"^\s+def test_", path.read_text(encoding="utf-8"), re.M))
        self.assertLessEqual(claimed, found + 5, "the document claims more tests than exist")
        self.assertGreaterEqual(claimed, 132, "the acceptance floor is 132")

    def test_the_unsandboxed_list_names_real_jobs(self):
        workflow = (REPO / ".github" / "workflows" / "android.yml").read_text(encoding="utf-8")
        jobs = set(re.findall(r"^  ([a-z][a-z0-9-]+):$", workflow, re.M))
        section = self.text.split("## 2.")[1].split("## 3.")[0]
        named = set(re.findall(r"\| `([a-z][a-z0-9-]+)` \|", section))
        self.assertTrue(named, "§2 lists no CI job")
        for job in named:
            self.assertTrue(job in jobs, f"§2 names the job {job}, which the workflow lacks")

    def test_no_retired_engine_is_presented_as_current(self):
        self.assertTrue("vieneu" not in self.text.lower() or "engine cũ" in self.text)
        self.assertTrue("NanoModelParityTest" not in self.text)


if __name__ == "__main__":
    unittest.main()
