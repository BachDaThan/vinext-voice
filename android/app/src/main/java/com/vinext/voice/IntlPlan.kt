package com.vinext.voice

import com.vinext.voice.SpeechPlan.Chunk
import com.vinext.voice.SpeechPlan.Gap

/**
 * [SpeechPlan] for Kokoro: chunks of whole sentences in any language, still
 * unnormalized (numbers and symbols are up to the G2P of the language).
 */
object IntlPlan {

    /** In half-width columns: a Han character says about as much as a word. */
    private const val MAX_COLUMNS = 200
    private const val FIRST_COLUMNS = 80
    private const val MIN_COLUMNS = 20

    private val PARAGRAPHS = Regex("[\\r\\n]+")
    private const val WIDE_ENDS = "。！？．…"
    private const val ENDS = ".!?$WIDE_ENDS"
    private const val CLOSERS = "\"'”’」』）)】》]»"
    private const val BREAKS = ",;:、，；：—"

    private fun columns(c: Char) = if (c.code >= 0x2E80) 3 else 1
    private fun columns(s: String) = s.sumOf { columns(it) }

    fun of(raw: String): List<Chunk> {
        val (cleaned, speakable) = Chunker.prepareText(asciiDigits(raw))
        if (!speakable) return emptyList()
        val out = ArrayList<Chunk>()
        for (paragraph in PARAGRAPHS.split(cleaned)) {
            val sentences = sentences(Chunker.normalize(paragraph)).flatMap { split(it, MAX_COLUMNS) }
            val packed = ArrayList<String>()
            for (s in sentences) {
                val last = packed.lastOrNull()
                val limit = if (out.isEmpty() && packed.size == 1) FIRST_COLUMNS else MAX_COLUMNS
                val fits = last != null && (columns(last) + columns(s) <= limit || columns(last) < MIN_COLUMNS)
                if (fits) packed[packed.lastIndex] = join(last!!, s) else packed += s
            }
            if (packed.isEmpty()) continue
            if (out.isNotEmpty()) out[out.lastIndex] = out.last().copy(gapAfter = Gap.PARAGRAPH)
            packed.mapTo(out) {
                val end = it.trimEnd { c -> c in CLOSERS }.lastOrNull()
                Chunk(it, if (end != null && end in ENDS) Gap.SENTENCE else Gap.MINOR)
            }
        }
        if (out.isNotEmpty()) out[out.lastIndex] = out.last().copy(gapAfter = Gap.NONE)
        return out.filter { c -> c.text.any { it.isLetterOrDigit() } }
    }

    private fun join(a: String, b: String) = if (columns(a.last()) > 1) a + b else "$a $b"

    /** Wide marks always end a sentence; ASCII ones only before a space. */
    private fun sentences(text: String): List<String> {
        val out = ArrayList<String>()
        var from = 0
        var i = 0
        while (i < text.length) {
            if (text[i] in ENDS) {
                var j = i + 1
                while (j < text.length && (text[j] in CLOSERS || text[j] in ENDS)) j++
                if (j == text.length || text[j] == ' ' || text[i] in WIDE_ENDS) {
                    out += text.substring(from, j).trim()
                    from = j
                }
                i = j
            } else {
                i++
            }
        }
        out += text.substring(from).trim()
        return out.filter { it.isNotEmpty() }
    }

    /** Cut an overlong sentence at a comma, else at a space, else anywhere. */
    private fun split(sentence: String, limit: Int): List<String> {
        if (columns(sentence) <= limit) return listOf(sentence)
        var end = 0
        var width = 0
        while (width + columns(sentence[end]) <= limit) width += columns(sentence[end++])
        if (Character.isLowSurrogate(sentence[end])) end--
        val half = end / 2
        fun cutAfter(match: (Char) -> Boolean) =
            (end - 1 downTo half).firstOrNull { match(sentence[it]) }?.plus(1)
        val cut = cutAfter { it in BREAKS } ?: cutAfter { it == ' ' } ?: end
        return listOf(sentence.substring(0, cut).trim()) + split(sentence.substring(cut).trim(), limit)
    }
}

/**
 * Other scripts' digits (１, १, ٣, 𝟏) as 0 to 9. `\d` matches them on Android
 * but not on the JVM, and the number readers index tables by digit.
 */
internal fun asciiDigits(text: String): String {
    if (text.none { it >= '\u0080' && (it.isDigit() || it.isSurrogate()) }) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        if (Character.isDigit(c)) out.append(Character.digit(c, 10)) else out.appendCodePoint(c)
        i += Character.charCount(c)
    }
    return out.toString()
}
