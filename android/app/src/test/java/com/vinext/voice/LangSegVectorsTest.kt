package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auto code-switching parity: `LanguageSegmenter.split` must produce the
 * same (lang, text) sequence as `scripts/vi_text.py::split_languages`
 * for every golden case (vectors/langseg_vectors.json), including the
 * NFC join invariant.
 */
class LangSegVectorsTest {

    @Test
    fun vectorsAgreeWithPythonSegmenter() {
        val cases = TestIo.resourceJsonArray("vectors/langseg_vectors.json")
        assertTrue("need vectors", cases.length() > 0)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val input = c.getString("in")
            val expectedSpans = c.getJSONArray("spans")
            val got = LanguageSegmenter.split(input)

            assertEquals("span count, case $i", expectedSpans.length(), got.size)
            for (j in 0 until expectedSpans.length()) {
                val exp = expectedSpans.getJSONObject(j)
                assertEquals("lang case $i span $j", exp.getString("lang"), got[j].lang)
                assertEquals("text case $i span $j", exp.getString("text"), got[j].text)
            }
            // NFC join invariant
            val joined = got.joinToString("") { it.text }
            val nfc = java.text.Normalizer.normalize(
                input, java.text.Normalizer.Form.NFC,
            )
            assertEquals("join case $i", nfc, joined)
        }
    }

    @Test
    fun kanaAndCjkRouteCorrectly() {
        assertEquals("ja", LanguageSegmenter.split("こんにちは")[0].lang)
        assertEquals("zh", LanguageSegmenter.split("你好世界")[0].lang)
        assertEquals("en", LanguageSegmenter.split("Hello there friend")[0].lang)
        assertEquals("vi", LanguageSegmenter.split("Tôi đi học")[0].lang)
    }
}
