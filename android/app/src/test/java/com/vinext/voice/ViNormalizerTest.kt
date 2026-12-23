package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The normalizer against sea-g2p's (normalizer_vectors.json), with the
 * deliberate differences listed in scripts/gen_android_assets.py.
 */
class ViNormalizerTest {

    @Test
    fun matchesTheReferenceVectors() {
        val cases = TestIo.resourceJson("vectors/normalizer_vectors.json").getJSONArray("cases")
        assertTrue(cases.length() >= 50)
        val wrong = (0 until cases.length()).map { cases.getJSONObject(it) }.mapNotNull { c ->
            val got = ViNormalizer.normalize(c.getString("text"), loanwords = false)
            val want = c.getString("expect")
            if (got == want) null else "${c.getString("text")}\n  want $want\n  got  $got"
        }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
    }

    @Test
    fun nothingTheModelMisreadsIsLeft() {
        // Digits are tone marks in the model's alphabet: none may survive.
        val texts = listOf(
            "LV99 HP 100/100 5.000.000đ 12:30 1/2 3.14159 v2.0.1 #7 @8 *9",
            "A1B2C3 10^3 50% 0912345678 1-2-3-4 MMXXVI ½ ² 99999999999999999999",
        )
        for (t in texts) {
            val out = ViNormalizer.normalize(t)
            assertTrue(out, out.isNotEmpty() && out.none { it.isDigit() })
        }
    }

    @Test
    fun numbers() {
        val want = mapOf(
            0L to "không", 10L to "mười", 15L to "mười lăm", 21L to "hai mươi mốt",
            105L to "một trăm lẻ năm", 1000L to "một nghìn",
            1_000_000L to "một triệu", 2_000_000_000L to "hai tỷ",
        )
        for ((n, words) in want) assertEquals(words, ViNumbers.cardinal(n))
    }
}
