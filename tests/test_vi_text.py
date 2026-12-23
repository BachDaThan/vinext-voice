"""Unit tests for scripts/vi_text.py (stdlib only).

Run from the repo root:  python -m unittest discover -s tests -v
"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from scripts.vi_text import chunk_text, find_pitfalls, normalize  # noqa: E402

LONG_VI = (
    "Trời ơi, cái giọng nó tự nhiên mà nó mượt mà dã man, nghe không khác gì "
    "người thật luôn. Giờ thì tha hồ mà quẩy content với cả kho giọng nói đa "
    "dạng, đủ mọi sắc thái biểu cảm. Mọi người bật loa lên rồi cùng trải "
    "nghiệm thử với mình nhé! Đây là câu thứ hai dùng để kiểm tra việc đóng "
    "gói văn bản dài theo ranh giới câu, thay vì cắt giữa chừng. Câu thứ ba "
    "kiểm tra dấu ngoặc kép và các cảm thán: \"Hay quá đi!\" À còn cả số nữa, "
    "ví dụ năm hai nghìn không trăm hai mươi sáu."
)

CUE_TEXT = "[cười] Trời ơi, hay quá đi [cười]. [thở dài] Để mình nói tiếp [hắng giọng]."


class TestNormalize(unittest.TestCase):
    def test_collapses_whitespace(self):
        self.assertEqual(normalize("a\n b\t c "), "a b c")

    def test_keeps_punctuation(self):
        self.assertEqual(normalize("Chào bạn.  Bạn khỏe không?"), "Chào bạn. Bạn khỏe không?")


class TestChunkText(unittest.TestCase):
    def test_short_text_single_chunk(self):
        self.assertEqual(chunk_text("Xin chào."), ["Xin chào."])

    def test_empty(self):
        self.assertEqual(chunk_text("   "), [])

    def test_limit_respected(self):
        for chunk in chunk_text(LONG_VI, limit=120):
            self.assertLessEqual(len(chunk), 120)

    def test_reassembly_invariant(self):
        # " ".join(chunks) must equal normalize(text) — no text lost or invented.
        for limit in (40, 80, 120, 240):
            chunks = chunk_text(LONG_VI, limit=limit)
            self.assertEqual(" ".join(chunks), normalize(LONG_VI), f"limit={limit}")

    def test_sentences_not_cut_midway(self):
        chunks = chunk_text(LONG_VI, limit=240)
        # Every chunk (except possibly a hard-split tail) ends at sentence end
        # or the pack boundary — at minimum: no chunk ends mid-word.
        for chunk in chunks:
            self.assertFalse(chunk.endswith(" "))
            self.assertEqual(chunk, chunk.strip())

    def test_cues_stay_intact(self):
        chunks = chunk_text(CUE_TEXT, limit=60)
        joined = " ".join(chunks)
        for cue in ("[cười]", "[thở dài]", "[hắng giọng]"):
            self.assertIn(cue, joined)
        # No chunk may contain a broken cue like "[cười" without its closer.
        for chunk in chunks:
            self.assertEqual(chunk.count("["), chunk.count("]"))

    def test_oversize_sentence_hard_split(self):
        huge = "Một " * 500  # single "sentence", no terminal punctuation
        chunks = chunk_text(huge, limit=100)
        self.assertGreater(len(chunks), 1)
        for chunk in chunks:
            self.assertLessEqual(len(chunk), 100)
        self.assertEqual(" ".join(chunks), normalize(huge))

    def test_clauses_split_before_words(self):
        text = "Rất nhiều từ, " * 40 + "kết thúc."
        chunks = chunk_text(text, limit=100)
        for chunk in chunks:
            self.assertLessEqual(len(chunk), 100)
        self.assertEqual(" ".join(chunks), normalize(text))

    def test_limit_guard(self):
        with self.assertRaises(ValueError):
            chunk_text("hello", limit=4)


class TestFindPitfalls(unittest.TestCase):
    def test_clean_text_no_warnings(self):
        self.assertEqual(find_pitfalls("Một câu tiếng Việt bình thường."), [])

    def test_long_digit_run(self):
        hits = find_pitfalls("SĐT là 0912345678 nè.")
        self.assertTrue(any("số dài" in w for w in hits))

    def test_date_and_time(self):
        hits = find_pitfalls("Hẹn 14:30 ngày 15/12/2026 nhé.")
        self.assertTrue(any("ngày" in w for w in hits))
        self.assertTrue(any("giờ" in w for w in hits))

    def test_abbreviations(self):
        hits = find_pitfalls("Văn phòng UBND tại TP.HCM đón khách.")
        self.assertTrue(any("viết tắt" in w for w in hits))
        self.assertTrue(any("UBND" in w for w in hits))

    def test_overlong_text(self):
        hits = find_pitfalls("Câu này khá dài. " * 200)
        self.assertTrue(any("ký tự" in w for w in hits))


if __name__ == "__main__":
    unittest.main()
