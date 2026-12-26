#!/usr/bin/env python3
"""The manifest a phone actually installs, and the foreground services it declares.

The crash this guards against: on Android 14 (SM-M515F) a model download asked
WorkManager to put its `SystemForegroundService` in the foreground, the service
declared no `foregroundServiceType`, and Android threw
`MissingForegroundServiceTypeException` — killing the app in the middle of a
download. WorkManager declares that service itself, so only this app's manifest
can add the type (a `tools:node="merge"` node), and no Kotlin test can see a
manifest at all: the JVM suite only ever runs library code.

These checks are plain XML parsing, so they run everywhere the Python suite runs.
"""
from __future__ import annotations

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
MANIFEST = REPO / "android" / "app" / "src" / "main" / "AndroidManifest.xml"
WORKER = (REPO / "android" / "app" / "src" / "main" / "java" / "com" / "vinext" / "voice"
          / "ModelDownloadWorker.kt")

ANDROID = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"

# foregroundServiceType value -> the permission Android 14 requires with it.
TYPE_PERMISSIONS = {
    "dataSync": "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "mediaPlayback": "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
}


class AndroidManifestTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Parsing is itself a check: a `tools:` attribute without the namespace
        # declaration (or a malformed node) fails here, not in the APK job.
        cls.root = ET.parse(MANIFEST).getroot()
        cls.text = MANIFEST.read_text(encoding="utf-8")

    def service(self, name: str) -> ET.Element:
        found = [s for s in self.root.iter("service")
                 if s.get(ANDROID + "name") == name]
        self.assertEqual(1, len(found), f"the manifest must declare {name} once")
        return found[0]

    def permissions(self) -> set[str]:
        return {p.get(ANDROID + "name") for p in self.root.findall("uses-permission")}

    def test_the_tools_namespace_is_declared(self):
        # `tools:node="merge"` needs it; without the declaration the merger
        # rejects the whole manifest.
        self.assertIn('xmlns:tools="http://schemas.android.com/tools"', self.text)

    def test_workmanager_service_carries_the_data_sync_type(self):
        service = self.service("androidx.work.impl.foreground.SystemForegroundService")
        self.assertEqual("dataSync", service.get(ANDROID + "foregroundServiceType"),
                         "API 34+ refuses a foreground service without a type")
        # The library already declares the node; replacing it would drop the
        # attributes WorkManager relies on.
        self.assertEqual("merge", service.get(TOOLS + "node"))

    def test_every_foreground_service_type_has_its_permission(self):
        self.assertIn("android.permission.FOREGROUND_SERVICE", self.permissions())
        declared = self.permissions()
        types = set()
        for service in self.root.iter("service"):
            value = service.get(ANDROID + "foregroundServiceType") or ""
            types.update(t for t in value.split("|") if t)
        self.assertTrue(types, "no foreground service is declared")
        for kind in sorted(types):
            self.assertIn(kind, TYPE_PERMISSIONS, f"unknown foreground type {kind}")
            self.assertIn(TYPE_PERMISSIONS[kind], declared,
                          f"foregroundServiceType={kind} needs its permission")

    def test_the_tts_service_stays_a_media_playback_service(self):
        # Reading aloud runs there (ReadingState); losing the type would be the
        # same crash on a different screen.
        service = self.service("com.vinext.voice.VinextVoiceService")
        self.assertEqual("mediaPlayback", service.get(ANDROID + "foregroundServiceType"))
        self.assertEqual("android.permission.BIND_TTS_SERVICE",
                         service.get(ANDROID + "permission"))
        self.assertEqual("true", service.get(ANDROID + "exported"))


class DownloadWorkerForegroundTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKER.read_text(encoding="utf-8")

    def test_it_asks_for_the_data_sync_type_on_q_and_later(self):
        self.assertIn("ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC", self.text)
        guard = re.search(r"SDK_INT\s*>=\s*(?:Build\.VERSION_CODES\.Q|29)\b", self.text)
        self.assertIsNotNone(guard, "the type is passed without an API guard")
        # The type and the manifest node must describe the same service.
        self.assertLess(guard.start(), self.text.index("FOREGROUND_SERVICE_TYPE_DATA_SYNC"))

    def test_a_refused_foreground_never_escapes(self):
        # One call site, inside try/catch: Android may refuse (start
        # restrictions) or throw MissingForegroundServiceTypeException, and the
        # download must continue either way.
        self.assertEqual(1, self.text.count("setForegroundAsync("))
        at = self.text.index("setForegroundAsync(")
        self.assertTrue(self.text[max(0, at - 300):at].rstrip().endswith("{")
                        or "try {" in self.text[max(0, at - 300):at],
                        "setForegroundAsync must sit inside try {")
        self.assertIn("catch (t: Throwable)", self.text[at:at + 600])

    def test_a_refusal_is_remembered_instead_of_retried(self):
        self.assertIn("foregroundAllowed", self.text)
        self.assertIn("notifyProgress(notificationId, id, done, total)", self.text)


if __name__ == "__main__":
    unittest.main()
