package com.vinext.voice.g2p

import java.text.Normalizer

/**
 * English for Kokoro: a port of the dictionary part of misaki's `en.py`
 * (Apache-2.0) with misaki's own dictionaries. What misaki takes from other
 * libraries is written anew: the word classes that tell "a record" from "to
 * record" are guessed from the neighbouring words instead of by spaCy, and
 * words in no dictionary go through [LetterToSound] instead of espeak-ng.
 *
 * EnglishG2pTest measures the agreement with misaki on whole sentences.
 */
class EnglishG2p(
    private val british: Boolean,
    private val dictionary: SortedLines,
    private val letters: LetterToSound,
) : G2p {

    private enum class Kind { WORD, NUMBER, MARK }

    /** [space]: whether white space follows. */
    private class Token(val text: String, val kind: Kind, var space: Boolean = false) {
        val lower = text.lowercase()
    }

    /** What comes after the word that is being pronounced. */
    private class Next(val vowel: Boolean?, val to: Boolean)

    override fun convert(text: String): String {
        val tokens = tokenize(text)
        val sounds = arrayOfNulls<String>(tokens.size)
        var next = Next(null, false)
        for (i in tokens.indices.reversed()) {
            val t = tokens[i]
            val ps = when (t.kind) {
                Kind.MARK -> MARKS[t.text] ?: t.text.takeIf { it in PUNCTUATION }.orEmpty()
                Kind.NUMBER -> number(t.text)
                Kind.WORD -> phrase(tokens, i, next)
            }
            sounds[i] = ps
            // The first sound after a word decides between "thuh" and "thee".
            val sound = ps.firstOrNull { it in VOWELS || it in CONSONANTS || it in PAUSES }
            next = Next(
                vowel = if (sound == null) next.vowel else if (sound in PAUSES) null else sound in VOWELS,
                to = t.lower == "to",
            )
        }
        val out = StringBuilder()
        for (i in tokens.indices) {
            out.append(sounds[i])
            if (tokens[i].space && out.isNotEmpty() && out.last() != ' ') out.append(' ')
        }
        return out.toString().trim().replace('ɾ', 'T').replace('ʔ', 't')
    }

    // ------------------------------------------------------------- tokens

    private fun tokenize(raw: String): List<Token> {
        var text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .replace('‘', '\'').replace('’', '\'').replace('–', '—').replace("--", "—")
        text = CLOCK.replace(text, " ")
        text = DOT.replace(text.replace("www.", "WWW dot "), " dot ")
        text = SAINT.replace(text, "Saint ")
        // Prices: the unit is read after the number.
        text = MONEY.replace(text) { m ->
            val (sign, whole, cents, scale) = m.destructured
            val (one, small) = CURRENCIES.getValue(sign)
            val amount = whole.replace(",", "")
            when {
                scale.isNotEmpty() -> "$whole${if (cents.isEmpty()) "" else ".$cents"}$scale ${one}s"
                cents.length == 2 && cents != "00" ->
                    "$whole ${plural(one, amount)} and ${cents.trimStart('0')} ${plural(small, cents)}"
                cents.isEmpty() || cents == "00" -> "$whole ${plural(one, amount)}"
                else -> "$whole.$cents ${one}s"
            }
        }
        val out = ArrayList<Token>()
        for (m in TOKENS.findAll(text)) {
            val s = m.value
            when {
                s.isBlank() -> out.lastOrNull()?.space = true
                s[0].isLetter() -> out += Token(s, Kind.WORD)
                s.last().isDigit() || s[0].isDigit() || s[0] == '-' && s.length > 1 ->
                    out += Token(s, Kind.NUMBER)
                s in SYMBOLS -> {
                    out.lastOrNull()?.space = true
                    out += Token(SYMBOLS.getValue(s), Kind.WORD, space = true)
                }
                s == "\"" -> {
                    // Straight quotes: opening ones have no space after them.
                    val opening = out.isEmpty() || out.last().space
                    out += Token(if (opening) "“" else "”", Kind.MARK)
                }
                s == "-" || s == "/" -> if (out.isNotEmpty()) out.last().space = true
                else -> out += Token(s, Kind.MARK)
            }
        }
        return out
    }

    private fun plural(unit: String, amount: String) =
        if (amount.trimStart('0') == "1" || unit == "pence") unit else unit + "s"

    // ------------------------------------------------------------ numbers

    private fun number(token: String): String {
        val suffix = token.takeLastWhile { it.isLetter() || it == '\'' }
        val body = token.dropLast(suffix.length).removePrefix("-").replace(",", "")
        val words = when {
            suffix in ORDINAL_SUFFIXES && '.' !in body -> EnglishNumbers.ordinal(body)
            '.' in body -> {
                val parts = body.split('.')
                (listOf(EnglishNumbers.cardinal(parts[0])) + parts.drop(1).map { EnglishNumbers.spell(it) })
                    .joinToString(" point ")
            }
            ',' !in token && body.length == 4 && !token.startsWith("-") -> EnglishNumbers.year(body)
            body.length > 1 && body[0] == '0' -> EnglishNumbers.spell(body)
            else -> EnglishNumbers.cardinal(body)
        }
        val spoken = (if (token.startsWith("-")) "minus $words" else words).split(' ')
            .joinToString(" ") { w ->
                if (w == "point") stress(lookup(w, null, null).orEmpty(), -2.0) else lookup(w, null, null).orEmpty()
            }
        return if (suffix == "s" || suffix == "'s") pluralSound(spoken) else spoken
    }

    // -------------------------------------------------------------- words

    /** One token, which may still be a compound such as "tear-stained". */
    private fun phrase(tokens: List<Token>, i: Int, next: Next): String {
        val text = tokens[i].text
        val tag = tag(tokens, i, next)
        special(text, tokens, i, next)?.let { return it }
        word(text, tag, next)?.let { return it }
        val parts = text.split('-').filter { it.isNotEmpty() }
        if (parts.size < 2) return unknown(text)
        val sounds = parts.map { word(it, null, Next(false, false)) ?: unknown(it) }.toMutableList()
        // Not every part of a compound can carry the main stress.
        val order = sounds.indices.sortedWith(compareBy({ 'ˈ' in sounds[it] }, { weight(sounds[it]) }, { it }))
        when {
            parts.size == 2 && parts[0].length == 1 -> sounds[1] = stress(sounds[1], -0.5)
            sounds.count { 'ˈ' in it } > (parts.size + 1) / 2 ->
                for (k in order.take(parts.size / 2)) sounds[k] = stress(sounds[k], -0.5)
        }
        return sounds.joinToString("")
    }

    private fun special(text: String, tokens: List<Token>, i: Int, next: Next): String? {
        val upper = text.length > 1 && text == text.uppercase()
        return when (text.lowercase()) {
            "a" -> if (text == "A" && next.vowel == null) "ˈA" else "ɐ"
            "an" -> "ɐn"
            "am" -> if (next.vowel == null || upper) dictionary["am"] else "ɐm"
            "i" -> "ˌI"
            "to" -> when (next.vowel) {
                null -> dictionary["to"]
                true -> "tʊ"
                false -> "tə"
            }
            "in" -> if (next.vowel == null) "ˈɪn" else "ɪn"
            "the" -> if (next.vowel == true) "ði" else "ðə"
            "used" -> if (next.to) (if (british) "jˈuːst" else "jˈust") else "jˈuzd"
            "vs", "vs." -> lookup("versus", null, next)
            // "that is it", but "the book that I read".
            "that" -> if (
                next.vowel == null || tokens.getOrNull(i + 1)?.lower in BE ||
                tokens.getOrNull(i - 1)?.kind != Kind.WORD
            ) {
                if (british) "ðˈat" else "ðˈæt"
            } else {
                if (british) "ðat" else "ðæt"
            }
            else -> if (ABBREVIATION.matches(text)) spell(text) else null
        }
    }

    private fun variants(word: String): String? {
        dictionary[word]?.let { return it }
        if (word.length < 2) return null
        val lower = word.lowercase()
        val capital = lower[0].uppercase() + lower.substring(1)
        return if (word == lower) dictionary[capital] else if (word == capital) dictionary[lower] else null
    }

    private fun known(word: String): Boolean = when {
        variants(word) != null -> true
        word.any { it !in 'a'..'z' && it !in 'A'..'Z' } -> false
        word.length == 1 -> true
        else -> word == word.uppercase() && word.length <= 5 || word.drop(1) == word.drop(1).uppercase()
    }

    private fun lookup(word: String, tag: String?, next: Next?): String? {
        val entry = variants(word)
            ?: (if (word.length > 1 && word == word.uppercase()) variants(word.lowercase()) else null)
            ?: return if (word.all { it.isLetter() }) spell(word) else null
        if ('|' !in entry) return entry
        // "DEFAULT|NOUN=...|VERB=...": None is the form before a pause.
        val forms = entry.split('|')
        val wanted = if (next?.vowel == null && next != null && forms.any { it.startsWith("None=") }) "None" else tag
        return forms.firstOrNull { it.startsWith("$wanted=") }?.substringAfter('=') ?: forms[0]
    }

    private fun word(raw: String, tag: String?, next: Next): String? {
        val lower = raw.lowercase()
        val emphasis = if (raw == lower) null else if (raw == raw.uppercase()) 2.0 else 0.5
        // Capitalized or shouted forms of ordinary words.
        val word = if (raw != lower && dictionary[raw] == null && (variants(lower) != null || inflected(lower, tag, next) != null)) {
            lower
        } else {
            raw
        }
        val sound = when {
            known(word) -> lookup(word, tag, next)
            word.endsWith("s'") && known(word.dropLast(2) + "'s") -> lookup(word.dropLast(2) + "'s", tag, next)
            word.endsWith("'") && known(word.dropLast(1)) -> lookup(word.dropLast(1), tag, next)
            else -> inflected(word, tag, next)
        } ?: return null
        return stress(sound, emphasis)
    }

    /** -s, -ed and -ing forms of a known word. */
    private fun inflected(w: String, tag: String?, next: Next): String? {
        fun stem(cut: Int, add: String = "") =
            (w.dropLast(cut) + add).takeIf { it.length > 1 && variants(it) != null }
        if (w.length > 2 && w.endsWith("s")) {
            val base = (if (w.endsWith("ss")) null else stem(1))
                ?: (if (w.endsWith("'s") || (w.length > 4 && w.endsWith("es") && !w.endsWith("ies"))) stem(2) else null)
                ?: (if (w.length > 4 && w.endsWith("ies")) stem(3, "y") else null)
            // A name nobody knows, with 's.
            if (base == null && w.endsWith("'s")) return pluralSound(word(w.dropLast(2), tag, next) ?: unknown(w.dropLast(2)))
            base?.let { return lookup(it, tag, next)?.let(::pluralSound) }
        }
        if (w.length > 3 && w.endsWith("d")) {
            val base = (if (w.endsWith("dd")) null else stem(1))
                ?: (if (w.length > 4 && w.endsWith("ed") && !w.endsWith("eed")) stem(2) else null)
            base?.let { return lookup(it, tag, next)?.let(::pastSound) }
        }
        if (w.length > 4 && w.endsWith("ing")) {
            val base = (if (w.length > 5) stem(3) else null) ?: stem(3, "e")
                ?: (if (w.length > 5 && DOUBLED.containsMatchIn(w)) stem(4) else null)
            base?.let { return lookup(it, tag, next)?.let { s -> stress(s, 0.5) }?.let(::ingSound) }
        }
        return null
    }

    private fun pluralSound(s: String) = when {
        s.isEmpty() -> s
        s.last() in "ptkfθ" -> s + "s"
        s.last() in "szʃʒʧʤ" -> s + (if (british) "ɪz" else "ᵻz")
        else -> s + "z"
    }

    private fun flaps(s: String) = !british && s.length > 1 && s.last() == 't' && s[s.length - 2] in FLAP_AFTER

    private fun pastSound(s: String) = when {
        s.isEmpty() -> s
        s.last() in "pkfθʃsʧ" -> s + "t"
        s.last() == 'd' -> s + (if (british) "ɪd" else "ᵻd")
        s.last() != 't' -> s + "d"
        flaps(s) -> s.dropLast(1) + "ɾᵻd"
        else -> s + (if (british) "ɪd" else "ᵻd")
    }

    private fun ingSound(s: String) = if (flaps(s)) s.dropLast(1) + "ɾɪŋ" else s + "ɪŋ"

    /** Letter by letter, the stress on the last one. */
    private fun spell(word: String): String {
        val names = word.filter { it.isLetter() }.map { dictionary[it.uppercase()] ?: return "" }
        val all = stress(names.joinToString(""), 0.0)
        val last = all.lastIndexOf('ˌ')
        return if (last < 0) all else all.replaceRange(last, last + 1, "ˈ")
    }

    private fun unknown(word: String): String {
        val plain = Normalizer.normalize(word.lowercase().replace('đ', 'd').replace("ß", "ss"), Normalizer.Form.NFD)
            .filter { it in 'a'..'z' }
        if (plain.isEmpty()) return ""
        // "Skywalker" is "sky" + "walker"; the longest first part wins.
        for (cut in plain.length - 3 downTo 3) {
            val a = dictionary[plain.substring(0, cut)]?.substringBefore('|') ?: continue
            val b = dictionary[plain.substring(cut)]?.substringBefore('|') ?: continue
            return stress(a, 2.0) + stress(b, -0.5)
        }
        val sound = letters.convert(plain)
        return if ('ˈ' in sound) sound else stress(stress(sound, -2.0), 2.0)
    }

    // ------------------------------------------------------- word classes

    /** NOUN, VERB, ADJ or VBD where the dictionary knows several readings. */
    private fun tag(tokens: List<Token>, i: Int, next: Next): String? {
        val entry = variants(tokens[i].lower) ?: return null
        if ('|' !in entry) return null
        val before = tokens.getOrNull(i - 1)?.takeIf { it.kind == Kind.WORD }?.lower
        val after = tokens.getOrNull(i + 1)?.takeIf { it.kind == Kind.WORD }?.lower
        fun has(form: String) = "|$form=" in entry
        if (has("VBD")) {
            return if (before == null || before in ASKS_VERB || before in DETERMINERS) null else "VBD"
        }
        return when {
            before in BE -> "ADJ"
            after == "to" && (has("ADJ") || has("ADV")) -> if (has("ADJ")) "ADJ" else "ADV"
            before in ASKS_VERB || before in SUBJECTS -> "VERB"
            before == null -> if (after in DETERMINERS || after in SUBJECTS) "VERB" else "NOUN"
            has("ADJ") && before in DETERMINERS && after != null && after !in FUNCTION -> "ADJ"
            before.endsWith("s") && before !in DETERMINERS && !before.endsWith("'s") && after in DETERMINERS -> "VERB"
            else -> "NOUN"
        }
    }

    // ------------------------------------------------------------- stress

    private fun weight(s: String) = s.sumOf { if (it in "AIOQWYʤʧ") 2L else 1L }

    /** `apply_stress` of misaki: from -2 (none) over -1 (weaker) to 2 (strong). */
    private fun stress(s: String, level: Double?): String {
        val none = 'ˈ' !in s && 'ˌ' !in s
        return when {
            level == null -> s
            level < -1 -> s.replace("ˈ", "").replace("ˌ", "")
            level == -1.0 || (level in -0.5..0.0 && 'ˈ' in s) -> s.replace("ˌ", "").replace('ˈ', 'ˌ')
            level in 0.0..1.0 && none -> beforeVowel(s, 'ˌ')
            level >= 1 && 'ˈ' !in s && 'ˌ' in s -> s.replace('ˌ', 'ˈ')
            level > 1 && none -> beforeVowel(s, 'ˈ')
            else -> s
        }
    }

    private fun beforeVowel(s: String, mark: Char): String {
        val at = s.indexOfFirst { it in VOWELS }
        return if (at < 0) s else s.substring(0, at) + mark + s.substring(at)
    }

    private companion object {
        const val VOWELS = "AIOQWYaiuæɑɒɔəɛɜɪʊʌᵻ"
        const val CONSONANTS = "bdfhjklmnpstvwzðŋɡɹɾʃʒʤʧθ"
        const val FLAP_AFTER = "AIOWYiuæɑəɛɪɹʊʌ"
        const val PAUSES = ";:,.!?—…"
        const val PUNCTUATION = ";:,.!?—…\"“”()"
        val MARKS = mapOf("«" to "“", "»" to "”", "[" to "(", "]" to ")", "`" to "")
        val SYMBOLS = mapOf("%" to "percent", "&" to "and", "+" to "plus", "@" to "at", "=" to "equals")
        val ORDINAL_SUFFIXES = setOf("st", "nd", "rd", "th")
        val CURRENCIES = mapOf("$" to ("dollar" to "cent"), "£" to ("pound" to "pence"), "€" to ("euro" to "cent"))
        val MONEY = Regex("([$£€])(\\d[\\d,]*)(?:\\.(\\d+))?( (?:hundred|thousand|million|billion|trillion))?\\b")
        val TOKENS = Regex(
            "\\s+|(?:\\p{L}\\.){2,}|(?:Mr|Mrs|Ms|Dr|Prof|St|Jr|Sr|vs)\\.(?=\\s)|" +
                "(?<![\\p{L}\\d])-?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)*(?:(?:st|nd|rd|th|'?s)(?!\\p{L}))?|\\d+|" +
                "\\p{L}+(?:['-]\\p{L}+)*(?:(?<=s)')?|[^\\p{L}\\d\\s]",
        )
        val CLOCK = Regex("(?<=\\d):(?=\\d\\d)")
        val DOT = Regex("(?<=\\p{L}{2})\\.(?=\\p{L}{2})")
        val SAINT = Regex("\\bSt\\. (?=\\p{Lu})")
        val ABBREVIATION = Regex("(?:\\p{L}\\.){2,}")
        val DOUBLED = Regex("([bcdgklmnprstvxz])\\1ing$|cking$")

        fun words(s: String) = s.split(' ').toSet()
        val BE = words("be is are was were been being am isn't wasn't aren't weren't seems looks stay stays stood standing")
        val DETERMINERS = words(
            "the a an this that these those my your his her its our their some any no every each another",
        )
        val SUBJECTS = words("i you he she it we they who")
        val ASKS_VERB = words(
            "to will would can could shall should may might must do does did don't doesn't didn't " +
                "won't wouldn't can't cannot couldn't shouldn't not let let's please i'll you'll he'll she'll we'll they'll " +
                "i'd you'd he'd she'd we'd they'd never and",
        )
        val FUNCTION = DETERMINERS + SUBJECTS + ASKS_VERB + BE +
            words("of in on at by for with from as and or but if than then so because when while where into")
    }
}
