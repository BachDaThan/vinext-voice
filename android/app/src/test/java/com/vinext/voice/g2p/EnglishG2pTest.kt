package com.vinext.voice.g2p

import com.vinext.voice.TestIo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** English against misaki + spaCy; the vectors come from GitHub Actions. */
class EnglishG2pTest {

    private val g2p = IntlG2p { TestIo.asset(it).readBytes() }

    private fun agreement(key: String, lang: String): Double {
        val sentences = TestIo.resourceJson("vectors/english_g2p_vectors.json").getJSONArray("sentences")
        var errors = 0
        var total = 0
        for (i in 0 until sentences.length()) {
            val s = sentences.getJSONObject(i)
            // Without espeak, misaki skips unknown words and times like 10:30.
            if (s.has("misaki_gap")) continue
            val want = s.getString(key)
            val got = g2p.forLanguage(lang).convert(s.getString("text"))
            if (System.getenv("G2P_VERBOSE") != null && want != got) println("$want\n$got\n")
            errors += editDistance(want, got)
            total += want.length
        }
        return 1 - errors.toDouble() / total
    }

    @Test
    fun agreesWithMisaki() {
        assertTrue("us ${agreement("us", "en-US")}", agreement("us", "en-US") > 0.995)
        assertTrue("gb ${agreement("gb", "en-GB")}", agreement("gb", "en-GB") > 0.995)
    }

    @Test
    fun namesOutsideTheDictionaryAreStillPronounced() {
        val en = g2p.forLanguage("en")
        assertEquals("ˈ", en.convert("Blorptown").filter { it == 'ˈ' })
        assertTrue(en.convert("Nguyễn").isNotEmpty())
        assertEquals("", en.convert("你好"))
        assertEquals("ˌʌp æt tˈɛn θˈɜɹTi", en.convert("up at 10:30"))
        assertTrue(en.convert("at St. Mary's").startsWith("æt sˈAnt"))
        assertTrue(en.convert("on www.example.com").endsWith(" dˈɑt ɪɡzˈæmpəl dˈɑt kˈɑm"))
    }
}

/** Levenshtein distance. */
internal fun editDistance(a: String, b: String): Int {
    var row = IntArray(b.length + 1) { it }
    for (i in a.indices) {
        val next = IntArray(b.length + 1)
        next[0] = i + 1
        for (j in b.indices) {
            next[j + 1] = minOf(next[j] + 1, row[j + 1] + 1, row[j] + if (a[i] == b[j]) 0 else 1)
        }
        row = next
    }
    return row[b.length]
}
