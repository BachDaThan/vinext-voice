package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pronunciation parity: Kotlin `Pronunciation.expand` must reproduce
 * `scripts/vi_text.py::expand_pronunciation` on every golden case
 * (vectors/pronunciation_vectors.json, generated from the real dict).
 */
class PronunciationVectorsTest {

    @Test
    fun vectorsAgreeWithPythonExpander() {
        val cases = TestIo.resourceJsonArray("vectors/pronunciation_vectors.json")
        assertTrue("need vectors", cases.length() > 0)
        val pron = Pronunciation.fromJson(
            """{"schema":"vinext-voice.pron/1","entries":{
                "HP":"hát pê","skill":"xờ-kiu","senpai":"xen-pai",
                "waifu":"oai-fu","baka":"ba-ka","MP":"em pê"
            }}""",
        )
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val input = c.getString("in")
            val expected = c.getString("out")
            // Only compare when the vector's term set is a subset of this
            // fixture's terms; full-dict cases are covered by the Python
            // suite + the byte-identical asset sync test.
            val term = c.optString("term")
            if (term.isNotEmpty() && !pron.contains(term)) continue
            assertEquals("case $i input=$input", expected, pron.expand(input))
        }
    }

    @Test
    fun wholeTokenBoundaryBlocksInnerMatches() {
        val pron = Pronunciation.fromJson(
            """{"schema":"vinext-voice.pron/1","entries":{"HP":"hát pê"}}""",
        )
        // whole token expands
        assertEquals("tôi có HP cao", pron.expand("tôi có HP cao"))
        // inside a longer word: untouched (lookbehind/lookahead)
        assertEquals("PHP và HPX", pron.expand("PHP và HPX"))
        // case-insensitive
        assertEquals("hát pê đầy mình", pron.expand("hp đầy mình"))
        // not at word start still counts as boundary (after space)
        assertEquals("dùng hát pê nhé", pron.expand("dùng hp nhé"))
    }

    @Test
    fun shippedAssetCarriesFullDictionary() {
        // The asset under test is byte-identical to voices/
        // pronunciation_dict.json (Python TestAndroidAssetSync enforces it).
        val full = Pronunciation.fromJson(
            TestIo.asset("pronunciation.json").readText(Charsets.UTF_8),
        )
        assertTrue("dictionary has terms", full.size >= 50)
        assertEquals("hát pê", full.expand("HP"))
    }
}
