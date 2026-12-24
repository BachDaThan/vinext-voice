package com.vinext.voice.g2p

/** Castilian Spanish. */
class SpanishG2p : RuleG2p(
    """
    ch ʧ
    ll ʎ
    ñ ɲ
    rr r
    ^r r
    (?<=[nls])r r
    r ɾ
    qu(?=[eiéí]) k
    q k
    ^hue w'e
    ^hié j'e
    ^hie j'e
    hu(?=[eé]) w
    h
    (?<=^|n)gu(?=[eiéí]) ɡ
    gu(?=[eiéí]) ɣ
    g(?=[eiéí]) x
    j x
    c(?=[eiéí]) θ
    z θ
    c k
    (?<=^|[mn])[bv] b
    [bv] β
    (?<=^|n)d d
    d$ d
    d ð
    (?<=^|n)gü ɡw
    gü ɣw
    (?<=^|n)g ɡ
    g(?=n) ɡ
    g ɣ
    w w
    ^x s
    x ks
    n(?=g) ŋ
    ^y$ i
    ay$ 'I
    ey$ 'A
    oy$ 'oɪ
    uy$ 'uj
    y$ 'i
    y ʝ
    ái(?![a-záéíóú]*[áéíóú]) 'I
    [aá]i(?![áéíóú]) 'I
    [eé]i(?=s$) 'ei
    [eé]i(?![áéíóú]) 'A
    [oó]i(?![áéíóú]) 'oɪ
    [aá]u(?![áéíóú]) 'W
    [eé]u(?![áéíóú]) 'eʊ
    i(?=[aeouáéóú]) j
    [uü](?=[aeoiáéóí]) w
    [aá] 'a
    e(?=n[bcdfgjkpqstvz]) 'ɛ|e
    [eé] 'e
    [ií] 'i
    [oó] 'o
    [uúü] 'u
    f f
    k k
    l l
    m m
    n n
    p p
    s s
    t t
    """,
) {
    override val weak = (
        "a al como con cuando de del el en la las le les lo los me mi mis nos o os para pero por porque que se si sin su " +
            "sus te tu tus u un y e ni"
        ).split(' ').toSet()
    override val decimalPoint = "coma"
    override val signs = mapOf('%' to "por ciento", '€' to "euros", '$' to "dólares", '&' to "y", '+' to "más")
    override val numbers = { n: Long ->
        thousands(
            n, ::small,
            { if (it == 1) "mil" else shorten(small(it)) + " mil" },
            { if (it == 1) "un millón" else shorten(small(it)) + " millones" },
        )
    }

    private fun shorten(s: String) = if (s.endsWith("veintiuno")) s.dropLast(9) + "veintiún" else s.removeSuffix("o").let {
        if (it.endsWith(" un") || it == "un") it else s
    }

    private fun small(n: Int): String = when {
        n < 30 -> UNITS[n]
        n < 100 -> TENS[n / 10 - 3] + if (n % 10 == 0) "" else " y " + UNITS[n % 10]
        n == 100 -> "cien"
        else -> HUNDREDS[n / 100 - 1] + if (n % 100 == 0) "" else " " + small(n % 100)
    }

    /** b, d and g are soft after a word that ends in a vowel. */
    override fun link(word: Word, sound: String): String {
        val soft = word.linked && word.before!!.text.last() !in "nm" && sound.isNotEmpty()
        return " " + if (!soft) sound else when (sound[0]) {
            'b' -> "β" + sound.drop(1)
            'd' -> if (word.before!!.text.last() == 'l') sound else "ð" + sound.drop(1)
            'ɡ' -> "ɣ" + sound.drop(1)
            else -> sound
        }
    }

    override fun stress(word: String): Int {
        word.indexOfFirst { it in "áéíóú" }.let { if (it >= 0) return it }
        val vowels = word.indices.filter { i ->
            val c = word[i]
            val silent = c == 'u' && i > 0 && (word[i - 1] == 'q' || word[i - 1] == 'g' && word.getOrNull(i + 1) in "ei")
            val glide = c in "iuü" && (word.getOrNull(i + 1) in "aeo" || (i > 0 && word[i - 1] in "aeo") ||
                (word.getOrNull(i + 1) in "iu" && word.getOrNull(i + 1) != c))
            c in "aeiouü" && !silent && !glide
        }
        if (vowels.isEmpty()) return word.indexOfFirst { it in "iuy" }
        return if (word.last() in "aeiouns" && vowels.size > 1) vowels[vowels.size - 2] else vowels.last()
    }

    private operator fun String.contains(c: Char?) = c != null && indexOf(c) >= 0

    private companion object {
        val UNITS = (
            "cero uno dos tres cuatro cinco seis siete ocho nueve diez once doce trece catorce quince dieciséis diecisiete " +
                "dieciocho diecinueve veinte veintiuno veintidós veintitrés veinticuatro veinticinco veintiséis veintisiete " +
                "veintiocho veintinueve"
            ).split(' ')
        val TENS = "treinta cuarenta cincuenta sesenta setenta ochenta noventa".split(' ')
        val HUNDREDS = (
            "ciento doscientos trescientos cuatrocientos quinientos seiscientos setecientos ochocientos novecientos"
            ).split(' ')
    }
}
