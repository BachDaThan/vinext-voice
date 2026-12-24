package com.vinext.voice

import java.text.Normalizer

/**
 * Auto code-switching segmenter — Kotlin port of `scripts/vi_text.py::
 * split_languages` (approach A: word-level classification with function/
 * signal word lists; kept byte-for-byte in sync via langseg_vectors.json
 * generated from the Python twin).
 *
 * Segments: 'vi' | 'ja' | 'en' | 'zh'.
 *  - word with kana -> ja; with CJK -> zh (post-pass: zh becomes ja when the
 *    whole text contains kana — anime novels);
 *  - word with the Vietnamese alphabet (precomposed ranges + đ) -> vi;
 *  - pure-ASCII word: VN function word -> vi, EN signal word -> en, else
 *    inherit previous word's language (vi at start);
 *  - non-word chars join the current span; adjacent equal languages merge.
 *
 * `"".join(chunks) == NFC(text)` is asserted by LanguageSegmenterTest.
 */
object LanguageSegmenter {

    data class Span(val lang: String, val text: String)

    /** Letters no other supported language has, plus common words. */
    fun looksVietnamese(text: String, lang: String): Boolean {
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC).lowercase()
        if (nfc.any { it in "ăđơư" || it.code in 0x1EA0..0x1EF9 }) return true
        // French has "là" and Portuguese "não": accents say nothing there.
        return Router.fold(lang).substringBefore('-') in setOf("en", "ja", "zh") &&
            WORD.findAll(nfc).any { w -> w.value.any { it.code > 127 } && w.value in VN_FUNCTION_WORDS + "chào" }
    }

    private val WORD = Regex("\\p{L}+")

    private data class Range(val lo: Int, val hi: Int)

    private val JA_KANA = listOf(
        Range(0x3040, 0x30FF), Range(0x31F0, 0x31FF), Range(0xFF66, 0xFF9F),
    )
    private val CJK = listOf(
        Range(0x3400, 0x4DBF), Range(0x4E00, 0x9FFF), Range(0xF900, 0xFAFF),
    )
    private val VI = listOf(
        Range(0x0102, 0x0103), Range(0x0110, 0x0111), Range(0x0128, 0x0129),
        Range(0x01A0, 0x01B1), Range(0x1EA0, 0x1EF9),
    )

    private val VN_FUNCTION_WORDS = setOf(
        "và", "là", "của", "được", "trong", "không", "người", "một", "các",
        "những", "với", "cho", "có", "này", "ấy", "sẽ", "đã", "đang", "rất",
        "vẫn", "như", "nhưng", "hay", "hoặc", "khi", "nếu", "mà", "thì",
        "bị", "phải", "rồi", "nữa", "chưa", "về", "tại", "từ", "đến", "ra",
        "vào", "lên", "xuống", "nhất", "bởi", "do", "theo", "giữa", "sau",
        "trước", "mỗi", "tất", "cả", "anh", "chị", "em", "tôi", "bạn", "họ",
        "mình", "ta", "thế", "vậy", "gì", "ai", "đâu", "nào", "kể", "xem",
        "biết", "nói", "làm", "đi", "lại", "còn", "chỉ", "cũng", "vừa",
        "mới", "hơn", "nhé", "ạ", "ơi", "chúng", "ông", "bà", "kia", "đó",
    )
    private val EN_SIGNAL_WORDS = setOf(
        "the", "and", "that", "with", "have", "this", "from", "they", "will",
        "would", "there", "their", "what", "about", "which", "when", "your",
        "make", "like", "time", "just", "know", "take", "people", "into",
        "year", "good", "some", "could", "them", "see", "other", "than",
        "then", "now", "look", "only", "come", "its", "over", "think", "also",
        "back", "after", "use", "two", "how", "our", "work", "first", "well",
        "way", "even", "new", "want", "because", "any", "these", "give",
        "day", "most", "never", "where", "while", "under", "between", "every",
        "though", "however", "still", "again", "once", "here", "why", "being",
        "through", "during", "before", "above", "below", "she", "he", "his",
        "her", "my", "me", "we", "us", "is", "are", "was", "were", "been",
        "am", "i", "not", "but", "or", "if", "so", "up", "out", "off", "all",
        "can", "should", "could", "may", "might", "must", "shall", "who",
        "whose", "how", "more", "much", "many", "very", "too", "did", "does",
        "doing", "done", "had", "has", "get", "got", "one", "two", "said",
        "say", "thing", "things", "man", "world", "life",
        "hand", "part", "place", "case", "week", "company", "system", "program",
        "question", "going", "love", "house", "school", "family", "story",
        "hello", "hey", "yes", "sorry", "thanks", "thank", "please", "okay",
        "goodbye", "bye", "welcome", "friend", "name", "really", "almost",
        "already", "everything", "nothing", "someone", "anyone", "everyone",
    )

    private fun inRanges(cp: Int, ranges: List<Range>): Boolean {
        for (r in ranges) if (cp in r.lo..r.hi) return true
        return false
    }

    private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit()

    /** Port of Python `_word_lang`. */
    private fun wordLang(word: String, prevLang: String): String {
        var asciiLetters = 0
        for (ch in word) {
            val cp = ch.code
            if (inRanges(cp, JA_KANA)) return "ja"
            if (inRanges(cp, CJK)) return "zh"
            if (inRanges(cp, VI) || ch == 'đ' || ch == 'Đ') return "vi"
            if (ch in 'A'..'Z' || ch in 'a'..'z') asciiLetters++
        }
        if (asciiLetters == 0) return prevLang
        val isAsciiAlpha = word.all { it in 'A'..'Z' || it in 'a'..'z' }
        if (isAsciiAlpha) {
            val low = word.lowercase()
            if (low in VN_FUNCTION_WORDS) return "vi"
            if (low in EN_SIGNAL_WORDS) return "en"
        }
        return prevLang
    }

    fun split(text: String): List<Span> {
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        val n = nfc.length
        val hasKana = (0 until n).any { inRanges(nfc[it].code, JA_KANA) }

        // word walk with classification (mirrors Python: isalnum word chunks)
        val spans = ArrayList<Triple<String, Int, Int>>() // lang, start, end
        var prevLang = "vi"
        var i = 0
        while (i < n) {
            if (isWordChar(nfc[i])) {
                var j = i
                while (j < n && isWordChar(nfc[j])) j++
                var lang = wordLang(nfc.substring(i, j), prevLang)
                if (lang == "zh" && hasKana) lang = "ja"
                spans.add(Triple(lang, i, j))
                prevLang = lang
                i = j
            } else {
                if (spans.isNotEmpty()) {
                    val last = spans.removeAt(spans.size - 1)
                    spans.add(Triple(last.first, last.second, i + 1))
                } else {
                    spans.add(Triple("vi", 0, i + 1))
                }
                i++
            }
        }

        // merge adjacent equal-language contiguous spans
        val merged = ArrayList<Triple<String, Int, Int>>()
        for (s in spans) {
            val m = merged.lastOrNull()
            if (m != null && m.first == s.first && m.third == s.second) {
                merged[merged.size - 1] = Triple(m.first, m.second, s.third)
            } else {
                merged.add(s)
            }
        }
        return merged.map { (lang, a, b) -> Span(lang, nfc.substring(a, b)) }
    }

    /** Text reconstructed from spans (must equal NFC(input)). */
    fun join(spans: List<Span>): String = spans.joinToString("") { it.text }
}
