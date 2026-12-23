package com.vinext.voice

import java.text.Normalizer

/**
 * Text preparation for VieNeu chunking — faithful Kotlin port of
 * `scripts/vi_text.py::chunk_text` (approach B in docs/ROUTER.md: sentence
 * packer with clause/word fallback).
 *
 * VieNeu's documented input limit is ~250 characters per `infer()` call, so
 * long text (e-books, articles) is split at sentence boundaries whenever
 * possible to avoid the stiff mid-sentence cut.
 *
 * Port contract: chunk_vectors.json (generated from the Python module) must
 * reproduce byte-for-byte in ChunkerVectorsTest.
 */
object Chunker {

    /** VieNeu documented per-call limit; keep a small safety margin. */
    const val DEFAULT_LIMIT = 240

    private val CLOSERS = charArrayOf('"', '\u201D', '\'', '\u00BB', ')', ']', '\u2026')
    private val TERMINAL = charArrayOf('.', '!', '?', '\u2026')

    // Python's Unicode `\s`, spelled out: Kotlin's RegexOption has no
    // UNICODE_CHARACTER_CLASS, and the JVM/Android engines disagree on `\s`.
    private const val PY_SPACE = "[\\s\\u000B\\u001C-\\u001F\\u0085\\p{Z}]"
    private val WS = Regex("$PY_SPACE+")
    private val CLAUSE = Regex("(?<=[,;:])$PY_SPACE+")

    // ---------------------------------------------------------------
    // Emoji / kaomoji / decoration preprocessor (disaster 1).
    // Byte-for-byte mirror of scripts/vi_text.py::prepare_text; the
    // expected outputs live in vectors/emoji_vectors.json (generated
    // from the Python reference).
    // ---------------------------------------------------------------

    private val EMOTION_MAP: List<Pair<List<String>, String>> = listOf(
        listOf("\uD83D\uDE02", "\uD83E\uDE23", "\uD83D\uDE06") to "[cười]",
        listOf("\uD83D\uDE2E\u200D\uD83D\uDCA8", "\uD83D\uDE14", "\uD83D\uDE1E")
            to "[thở dài]",
        listOf("\uD83D\uDE2D", "\uD83D\uDE22") to "[khóc nhẹ]",
    )
    private val SEPARATOR_RUN = Regex("[*=~-]{3,}")
    private val KAOMOJI_LITERALS: List<String> = listOf(
        "(╯°□°）╯︵ ┻━┻",
        "┬─┬ノ( º _ ºノ)",
        "༼ つ ◕_◕ ༽つ",
        "(￣▽￣)",
        "¯\\_(ツ)_/¯",
        "^_^", "^-^", "^..^",
        "T_T", "T.T", ">_<",
        "O_O", "o_o", ";_;",
        "u_u", "n_n", "^^",
        "XD", "xD", ":')",
        ":)", ":D", ":P", ";)",
    ).sortedByDescending { it.length }
    private val ACTING_TAG = Regex("\\[[^\\[\\]]{1,24}\\]")
    private val ADJACENT_TAG = Regex("(\\[[^\\[\\]]{1,24}\\])(?=\\1)")
    private val EMOJI_RANGES = listOf(0x1F300..0x1FAFF, 0x2600..0x27BF)
    private val ZWJ_RESIDUES = listOf(
        "\u200D", "\uFE0F", "\u200E", "\u200F", "\u2060", "\u20E3",
    )

    /** Map expressive emoji to acting tags; strip all decoration. */
    fun preprocessEmojis(text: String): String {
        var t = Normalizer.normalize(text, Normalizer.Form.NFC)
        for ((emojis, tag) in EMOTION_MAP) {
            for (emoji in emojis) t = t.replace(emoji, tag)
        }
        while (true) {
            val t2 = ADJACENT_TAG.replace(t, "")
            if (t2 == t) break
            t = t2
        }
        t = SEPARATOR_RUN.replace(t, "")
        for (face in KAOMOJI_LITERALS) t = t.replace(face, "")
        t = filterEmojiRanges(t)
        for (residue in ZWJ_RESIDUES) t = t.replace(residue, "")
        return Normalizer.normalize(t, Normalizer.Form.NFC)
    }

    /** A letter/digit outside acting tags must survive (else: skip model). */
    fun isSpeakable(text: String): Boolean {
        val outside = ACTING_TAG.replace(text, " ")
        return outside.any { it.isLetterOrDigit() }
    }

    /** Full pre-pass: (cleanedText, speakable) — mirrors prepare_text(). */
    fun prepareText(text: String): Pair<String, Boolean> {
        val cleaned = preprocessEmojis(text)
        return cleaned to isSpeakable(cleaned)
    }

    /** Drop codepoints inside EMOJI_RANGES (surrogate aware, O(n)). */
    private fun filterEmojiRanges(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c) && i + 1 < text.length &&
                Character.isLowSurrogate(text[i + 1])
            ) {
                val full = Character.toCodePoint(c, text[i + 1])
                if (EMOJI_RANGES.any { full in it }) {
                    i += 2
                    continue
                }
                out.append(c).append(text[i + 1])
                i += 2
                continue
            }
            val cp = c.code
            if (EMOJI_RANGES.any { cp in it }) {
                i += 1
                continue
            }
            out.append(c)
            i += 1
        }
        return out.toString()
    }

    /** Collapse whitespace/newlines into single spaces and strip. */
    fun normalize(text: String): String =
        WS.replace(text, " ").trim()

    /** Split into sentences, keeping terminal punctuation attached. */
    fun sentences(text: String): List<String> {
        val out = ArrayList<String>()
        val buf = StringBuilder()
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            buf.append(ch)
            if (ch in TERMINAL) {
                var j = i + 1
                while (j < n && text[j] in CLOSERS) {
                    j++
                }
                if (j >= n || text[j].isWhitespace()) {
                    buf.append(text, i + 1, j)
                    val sentence = buf.toString().trim()
                    if (sentence.isNotEmpty()) out.add(sentence)
                    buf.setLength(0)
                    while (j < n && text[j].isWhitespace()) j++
                    i = j
                    continue
                }
            }
            i++
        }
        val tail = buf.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    /** Hard-split one oversized sentence: clauses first, then words. */
    private fun splitLong(sentence: String, limit: Int): List<String> {
        val pieces = ArrayList<String>()
        var cur = ""
        for (part in CLAUSE.split(sentence)) {
            val cand = if (cur.isEmpty()) part else "$cur $part".trim()
            if (cand.length <= limit) {
                cur = cand
                continue
            }
            if (cur.isNotEmpty()) {
                pieces.add(cur)
                cur = ""
            }
            if (part.length <= limit) {
                cur = part
                continue
            }
            var wordCur = ""
            for (word in part.split(WS)) {
                val wordCand = if (wordCur.isEmpty()) word else "$wordCur $word".trim()
                if (wordCand.length <= limit) {
                    wordCur = wordCand
                } else {
                    if (wordCur.isNotEmpty()) pieces.add(wordCur)
                    // A single token longer than the limit cannot be split
                    // without breaking the word; pass it through and let the
                    // engine error loudly rather than silently mangling it.
                    wordCur = word
                }
            }
            if (wordCur.isNotEmpty()) pieces.add(wordCur)
        }
        if (cur.isNotEmpty()) pieces.add(cur)
        return pieces
    }

    /**
     * Pack [text] into chunks of at most [limit] characters.
     *
     * Invariant: `" ".join(chunk_text(t)) == normalize(t)` for any text whose
     * tokens all fit inside [limit] (enforced by tests/test_vi_text.py on the
     * Python side and by ChunkerVectorsTest here).
     */
    fun chunkText(text: String, limit: Int = DEFAULT_LIMIT): List<String> {
        require(limit >= 16) { "limit must be >= 16" }
        val normalized = normalize(text)
        if (normalized.isEmpty()) return emptyList()
        if (normalized.length <= limit) return listOf(normalized)

        val chunks = ArrayList<String>()
        var cur = ""
        for (sentence in sentences(normalized)) {
            if (sentence.length > limit) {
                if (cur.isNotEmpty()) {
                    chunks.add(cur)
                    cur = ""
                }
                chunks.addAll(splitLong(sentence, limit))
                continue
            }
            val cand = if (cur.isEmpty()) sentence else "$cur $sentence".trim()
            if (cand.length <= limit) {
                cur = cand
            } else {
                if (cur.isNotEmpty()) chunks.add(cur)
                cur = sentence
            }
        }
        if (cur.isNotEmpty()) chunks.add(cur)
        return chunks
    }
}
