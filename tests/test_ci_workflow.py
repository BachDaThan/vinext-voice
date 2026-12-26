#!/usr/bin/env python3
"""The CI workflow must only name files that exist.

A workflow is the one file nobody compiles: when an engine is retired or a test
file is renamed, the YAML happily keeps pointing at `NanoModelParityTest` and the
build only fails in CI, minutes later. These checks are pure text parsing (no
PyYAML in `requirements.txt`), so they run everywhere the suite runs.
"""
from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
WORKFLOW = REPO / ".github" / "workflows" / "android.yml"
TESTS = REPO / "android" / "app" / "src" / "test" / "java"


class CiWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text(encoding="utf-8")
        cls.scripts = {p.name for p in (REPO / "scripts").glob("*.py")}
        cls.kotlin_tests = {p.stem for p in TESTS.rglob("*Test.kt")}

    def job(self, name: str) -> str:
        """The YAML block of one job, from `  <name>:` to the next top job."""
        start = self.text.index(f"\n  {name}:")
        rest = self.text[start + 1:]
        match = re.search(r"\n  [a-z][a-z0-9-]*:", rest[1:])
        return rest if match is None else rest[: match.start() + 1]

    def test_every_referenced_script_exists(self):
        for name in sorted(set(re.findall(r"scripts/([a-z0-9_]+\.py)", self.text))):
            self.assertTrue(name in self.scripts, f"the workflow runs scripts/{name}")

    def test_every_referenced_kotlin_test_exists(self):
        picked = re.findall(r"--tests\s+'?[^'\s]*?\.([A-Za-z0-9_]+Test)'?", self.text)
        picked += re.findall(r"^\s+test:\s*(\w+)\s*$", self.text, re.M)
        self.assertTrue(picked, "the workflow selects no JUnit class")
        for name in sorted(set(picked)):
            self.assertTrue(name in self.kotlin_tests, f"the workflow selects {name}")

    def test_the_model_matrix_points_at_a_real_reference_script(self):
        engines = re.findall(r"^\s+- engine:\s*(\S+)\s*$", self.job("model"), re.M)
        self.assertTrue(engines, "the model job lost its matrix")
        for engine in engines:
            self.assertTrue(
                f"{engine}_reference.py" in self.scripts,
                f"matrix engine {engine!r} has no scripts/{engine}_reference.py",
            )

    def test_retired_engines_are_not_built_any_more(self):
        for retired in ("NanoModelParityTest", "TurboModelParityTest",
                        "vieneu", "scripts/vieneu"):
            self.assertTrue(retired not in self.text, f"the workflow still names {retired}")

    def test_the_python_suite_gate_is_the_same_suite(self):
        job = self.job("python-parity")
        self.assertTrue("tests/" in job, "the job must run the suite")
        self.assertTrue("discover" in job or "pytest" in job, "how does it run them?")
        self.assertTrue("check_kotlin_structure.py" in self.job("android-unit-tests"))
        # Every generator the job checks for staleness must exist and be run.
        for generator in ("gen_registry", "gen_packs", "gen_ota_manifest",
                          "gen_android_assets"):
            self.assertTrue(f"scripts/{generator}.py" in job, f"{generator} is not run")

    def test_the_apk_contents_gate_lists_bundled_assets(self):
        # The check that fails if the APK loses an asset must name assets that
        # the build really ships (see android/app/src/main/assets).
        assets = REPO / "android" / "app" / "src" / "main" / "assets"
        line = next((l for l in self.text.splitlines() if "NOTICE.txt g2p/" in l), "")
        self.assertTrue(line, "the APK asset list is gone")
        plain = re.sub(r"\{\w+(?:,\w+)*\}", " ", line)  # unfold g2p/{en_us,en_gb}
        names = [n for n in re.findall(r"[\w./]+\.(?:txt|dict|bin|json)", plain)]
        self.assertTrue(names, "the APK gate lists no file")
        for name in names:
            self.assertTrue((assets / name).is_file(), f"the APK gate wants {name}")

    def test_cmake_builds_exactly_the_sources_the_host_test_compiles(self):
        # These two lists drifted apart once: CMakeLists asked for
        # core/vericode.cert.c (a file that never existed, the vendored one is
        # core/vericode_cert.c) and listed smt.c/vericode.c twice, so only the
        # NDK job could see it. The host script is the one list we can run here.
        cpp = REPO / "android" / "app" / "src" / "main" / "cpp"
        cmake = (cpp / "CMakeLists.txt").read_text(encoding="utf-8")
        block = re.search(r"add_library\(vinext_voice_sdk SHARED(.*?)\n\)", cmake, re.S)
        self.assertIsNotNone(block, "the SDK target is gone")
        listed = [line.strip() for line in block.group(1).splitlines()
                  if line.strip() and not line.strip().startswith("#")]
        self.assertTrue(listed, "the target lists no source")
        for name in listed:
            self.assertTrue((cpp / name).is_file(), f"CMakeLists.txt lists missing {name}")
            self.assertEqual(1, listed.count(name), f"{name} is listed twice")

        host = (REPO / "scripts" / "host_test_voice_sdk.sh").read_text(encoding="utf-8")
        array = re.search(r"^SDK_SOURCES=\((.*?)^\)", host, re.S | re.M)
        self.assertIsNotNone(array, "the host test lost its source list")
        compiled = {line.split("$CPP/")[-1].strip('"') for line in array.group(1).splitlines()
                    if "$CPP/" in line}
        # vinext_jni.c is deliberately not linked into the .so: the host script
        # syntax-checks it against the stub jni.h instead (see the README).
        self.assertEqual(set(listed) - {"vinext_jni.c"}, compiled,
                         "the host test and the NDK build compile different C files")
        self.assertIn("-c \"$CPP/vinext_jni.c\"", host.replace("\\n", "\n"))

    def test_native_core_is_opt_in_and_gpl_is_never_built(self):
        # -PwithNativeCore is the only thing that puts our .so in a CI APK, and
        # the GPL-3 espeak flavor must never be built (LICENSES.md §5).
        gradle = (REPO / "android" / "app" / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertTrue("-PwithNativeCore" in self.text)
        self.assertTrue("withEspeakNg" in gradle, "the opt-in flavor is still there")
        self.assertTrue("-PwithEspeakNg" not in self.text,
                        "CI must not build the GPL-3 espeak flavor")


if __name__ == "__main__":
    unittest.main()
