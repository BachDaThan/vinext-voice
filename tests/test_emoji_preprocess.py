"""Hidden edge-case suite part 2 — disaster 1: the emoji/kaomoji storm.

A passage stuffed with 😂🤣😭💢, kaomoji (╯°□°）╯︵ ┻━┻, separator runs
(***===~~~) and emoji-only lines must come out as clean Vietnamese text
with acting tags — never crash, never feed an emoji graveyard to the
model, and skip SAFELY when nothing speakable survives.
"""
from __future__ import annotations

import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO))

from scripts.vi_text import (  # noqa: E402
    is_speakable,
    prepare_text,
    preprocess_emojis,
)

STORM = (
    "😂🤣😭💢😂🤣😭 (╯°□°）╯︵ ┻━┻ ┬─┬ノ( º _ ºノ) ***===~~~ --- \n"
    "T_T O_O ^_^ ;_; 😍❤️🌹 1️⃣2️⃣3️⃣ \n"
    "👋🏽🌸⭐✨🎉🔥💯👍🏽\n"
    "Tôi rất vui và hạnh phúc khi đọc truyện.\n"
)


class EmojiPreprocessTest(unittest.TestCase):
    def test_emotion_mapping(self):
        out = preprocess_emojis("cô ấy 🤣 quá 😭 luôn 😔")
        self.assertIn("[cười]", out)
        self.assertIn("[khóc nhẹ]", out)
        self.assertIn("[thở dài]", out)
        self.assertNotIn("🤣", out)
        self.assertNotIn("😭", out)
        self.assertNotIn("😔", out)

    def test_adjacent_duplicates_collapse(self):
        # 😂🤣 both map to [cười] -> exactly one tag, not two
        out = preprocess_emojis("😂🤣 vui")
        self.assertEqual(out.count("[cười]"), 1)

    def test_separators_removed(self):
        out = preprocess_emojis("Chương 1 ***===~~~ Chương 2 --- giữa")
        for run in ("***", "===", "~~~", "---"):
            self.assertNotIn(run, out)
        self.assertIn("Chương 1", out)
        self.assertIn("Chương 2", out)

    def test_kaomoji_removed(self):
        out = preprocess_emojis("bực (╯°□°）╯︵ ┻━┻ quá T_T ^_^")
        for face in ("┻", "T_T", "^_^"):
            self.assertNotIn(face, out)
        self.assertIn("bực", out)
        self.assertIn("quá", out)

    def test_unicode_ranges_stripped(self):
        out = preprocess_emojis("trời \U0001F31E và \u2600\ufeff")
        self.assertNotIn("\U0001F31E", out)
        self.assertNotIn("\u2600", out)
        self.assertIn("trời", out)

    def test_zwj_and_keycap_residues_gone(self):
        # 👋🏽 = 1F44B+1F3FD (both in range); 1️⃣ keeps the digit, drops
        # FE0F/20E3; a broken ZWJ half must not survive either.
        out = preprocess_emojis("chào \U0001F44B\U0001F3FD 1️⃣ x\u200dy")
        self.assertNotIn("\ufe0f", out)
        self.assertNotIn("\u20e3", out)
        self.assertNotIn("\u200d", out)
        self.assertIn("1", out)
        self.assertIn("chào", out)

    def test_speakable_rules(self):
        # emoji-only passage: mapped to tags but NO words -> not speakable
        _, ok = prepare_text("😂🤣😭💢")
        self.assertFalse(ok)
        # words + tags -> speakable
        _, ok = prepare_text("Được [cười] thật sự")
        self.assertTrue(ok)
        # pure punctuation / separators -> not speakable
        self.assertFalse(is_speakable("*** === ~~~"))
        self.assertFalse(is_speakable("   \n  "))

    def test_storm_never_crashes_and_cleans(self):
        out, ok = prepare_text(STORM)
        self.assertTrue(ok, "storm has vietnamese words")
        self.assertIn("[cười]", out)
        self.assertIn("[khóc nhẹ]", out)
        self.assertNotIn("┻", out)
        self.assertNotIn("***", out)
        self.assertNotIn("\U0001F44B", out)
        self.assertNotIn("\U0001F31E", out)
        # vietnamese words survive
        self.assertIn("và", out)

    def test_deterministic(self):
        self.assertEqual(prepare_text(STORM), prepare_text(STORM))

    def test_identity_on_plain_text(self):
        plain = "Tôi đi học ở trường mỗi ngày."
        self.assertEqual(preprocess_emojis(plain), plain)


class SynthSkipTest(unittest.TestCase):
    """Disaster 1 end-game: emoji-only input = no model import, no file."""

    def test_synthesize_skips_before_heavy_import(self):
        import scripts.synth_vi as sv

        before = "onnxruntime" in sys.modules
        out_path = REPO / "build" / "should_not_exist_emoji.wav"
        if out_path.exists():
            out_path.unlink()
        with self.assertRaises(SystemExit):
            sv.synthesize("😂🤣😭💢", "vizipvoice", None, out=out_path, limit=240)
        self.assertEqual("onnxruntime" in sys.modules, before,
                         "emoji-only must not import onnxruntime")
        self.assertFalse(out_path.exists(),
                         "emoji-only must not write an audio file")

    def test_synthesize_anime_skips_too(self):
        import scripts.synth_anime as sa

        before = "onnxruntime" in sys.modules
        out_path = REPO / "build" / "should_not_exist_anime.wav"
        if out_path.exists():
            out_path.unlink()
        with self.assertRaises(SystemExit):
            sa.synthesize(
                "😂😭(╯°□°）╯︵ ┻━┻", out_path,
                ref_audio=None, register_name=None, register_save=False,
                preset_voice=None, ref_text=None, steps=8, speed=1.0, limit=240,
            )
        self.assertEqual("onnxruntime" in sys.modules, before)
        self.assertFalse(out_path.exists())


if __name__ == "__main__":
    unittest.main()
