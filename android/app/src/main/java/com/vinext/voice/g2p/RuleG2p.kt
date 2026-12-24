package com.vinext.voice.g2p

import java.text.Normalizer
import java.util.Locale

/**
 * Pronunciation by spelling rules, for languages whose spelling is regular
 * enough. The rules are written for this app (no espeak data); the symbols
 * are the ones Kokoro was trained with.
 */
abstract class RuleG2p(rules: String) : G2p {

    /** "regex output" lines, tried in order at each letter. In the output, '
     * marks the vowel that carries the stress if this part is stressed;
     * "A|B" is A when stressed and B otherwise. */
    private val rules = rules.trimIndent().lines().filter { it.isNotBlank() }.map { line ->
        val at = line.indexOf(' ')
        Regex(if (at < 0) line else line.substring(0, at)) to (if (at < 0) "" else line.substring(at + 1).trim())
    }

    protected class Word(val text: String, val before: Word?) {
        var after: Word? = null

        /** Nothing but a space between this word and the one before. */
        var linked = false
    }

    protected abstract val numbers: (Long) -> String
    protected abstract val decimalPoint: String
    protected open val signs: Map<Char, String> = emptyMap()

    /** Words that are not stressed inside a sentence. */
    protected open val weak: Set<String> = emptySet()

    /** Index of the stressed letter, or -1. */
    protected abstract fun stress(word: String): Int

    protected open fun exception(word: Word): String? = null

    /** Joins the sounds of a word to the word before it. */
    protected open fun link(word: Word, sound: String): String = " $sound"

    override fun convert(text: String): String {
        val t = spellNumbers(Normalizer.normalize(text, Normalizer.Form.NFC)).lowercase(Locale.ROOT).replace('’', '\'')
        val out = StringBuilder()
        var before: Word? = null
        val tokens = TOKEN.findAll(t).toList()
        val words = tokens.map { m ->
            if (m.groupValues[1].isEmpty()) return@map null
            Word(m.value.trim('\''), before).also {
                it.linked = m.range.first > 0 && t[m.range.first - 1] == ' ' && m.range.first > 1 && t[m.range.first - 2].isLetterOrDigit()
                before?.after = it
                before = it
            }
        }
        tokens.forEachIndexed { i, m ->
            val word = words[i]
            if (word == null) {
                out.append(MARKS[m.value] ?: m.value)
            } else {
                val sound = link(word, sound(word))
                // A liaison closes the word before.
                if (!sound.startsWith(" ")) while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
                val start = out.isEmpty() || out.last() == ' ' || out.last() in "“(—"
                out.append(if (start) sound.trimStart() else sound)
            }
        }
        // Kokoro knows the tilde only as a separate character.
        return Normalizer.normalize(out, Normalizer.Form.NFD).replace(Regex("\\s+"), " ").replace(Regex(" (?=[.,;:!?”)…])"), "").trim()
    }

    private fun sound(word: Word): String {
        val weakHere = word.text in weak && (word.after != null || word.before != null)
        val found = exception(word) ?: apply(word.text, stress(word.text))
        return if (weakHere) found.replace("ˈʌ", "ə").replace("ˈ", "") else found
    }

    protected fun apply(word: String, stressed: Int): String {
        val out = StringBuilder()
        var i = 0
        while (i < word.length) {
            // Whole characters: Android's regex engine crashes the process when
            // a match starts between the two halves of one, as in "𠮷".
            var length = Character.charCount(word.codePointAt(i))
            for ((pattern, sound) in rules) {
                val m = pattern.matchAt(word, i) ?: continue
                if (m.value.isEmpty()) continue
                length = m.value.length
                out.append(
                    if (stressed in i until i + length) sound.substringBefore('|').replace('\'', 'ˈ')
                    else sound.substringAfter('|').replace("'", ""),
                )
                break
            }
            i += length
        }
        return out.toString()
    }

    private fun spellNumbers(text: String): String {
        var t = text.replace(Regex("(?<=\\d)[.,\u00A0\u202F ](?=\\d{3}(?!\\d))"), "")
        for ((sign, name) in signs) t = t.replace(Regex("$BEFORE\\Q$sign\\E(\\d+)"), "$1 $name").replace(sign.toString(), " $name ")
        t = Regex("(\\d+)[.,](\\d+)").replace(t) { m ->
            val (whole, part) = m.destructured
            "$whole $decimalPoint " + if (part.startsWith("0")) part.toList().joinToString(" ") else part
        }
        return Regex("\\d+").replace(t) { m ->
            // Long ones are codes and phone numbers.
            val n = if (m.value.length <= 9) m.value.toLong() else -1
            " " + (if (n >= 0) numbers(n) else m.value.map { numbers((it - '0').toLong()) }.joinToString(" ")) + " "
        }.replace(Regex(" +"), " ")
    }

    companion object {
        private const val BEFORE = "(?<!\\d)"
        private val TOKEN = Regex("([\\p{L}\\p{M}']*\\p{L}[\\p{L}\\p{M}']*)|[\\s\\S]")
        private val MARKS = mapOf(
            "¿" to "", "¡" to "", "«" to "“", "»" to "”", "।" to ".", "॥" to ".", "–" to "—", "-" to " ", "'" to "", "\n" to " ",
            "[" to "(", "]" to ")", "/" to " ", "*" to "", "_" to " ", "#" to "",
        )

        /** Letters standing for vowels in the Latin languages. */
        const val VOWELS = "aeiouyàáâãäåèéêëìíîïòóôõöùúûüýÿœæ"

        /** Glues number words for the hundreds pattern most languages share. */
        internal fun thousands(n: Long, small: (Int) -> String, thousand: (Int) -> String, million: (Int) -> String): String {
            if (n == 0L) return small(0)
            val parts = ArrayList<String>()
            val m = (n / 1_000_000).toInt()
            val k = (n / 1000 % 1000).toInt()
            val r = (n % 1000).toInt()
            if (m > 0) parts += million(m)
            if (k > 0) parts += thousand(k)
            if (r > 0) parts += small(r)
            return parts.joinToString(" ")
        }
    }
}
