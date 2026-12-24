package com.vinext.voice.g2p

/** Brazilian Portuguese. */
class PortugueseG2p : RuleG2p(
    """
    lh lj
    nh ɲ
    ch ʃ
    h
    rr x
    ^r x
    (?<=[nls])r x
    (?<=[$VOWELS])r(?=[$VOWELS]) ɾ
    (?<=[$VOWELS])r(?=[^$VOWELS]) ɾə
    r r
    qu(?=[eiéêí]) k
    qu kw
    q k
    gu(?=[eiéêí]) ɡ
    gu(?=[aoáãâó]) ɡw
    g(?=[eiéêí]) ʒ
    g ɡ
    j ʒ
    c(?=[eiéêí]) s
    ç s
    c k
    sc(?=[eiéêí]) s
    ss s
    s(?=[bdgmnrvlz]) z
    (?<=[$VOWELS])s(?=[$VOWELS]) z
    s s
    ^ex(?=[$VOWELS]) 'ez
    x(?=[tpc]) s
    x ʃ
    z$ s
    z z
    d(?=[ií]|es?$) ʤ
    t(?=[ií]|es?$) ʧ
    d d
    t t
    [aá]l(?![$VOWELS]|h) 'W
    [oó]l(?![$VOWELS]|h) 'ɔl
    (?<=[$VOWELS])l(?![$VOWELS]) ʊ
    l l
    ões 'õɪŋs
    õe 'õɪŋ
    õ 'õ
    ãe 'ɐ̃y
    ão 'ɐ̃ʊ̃
    ã 'ɐ̃
    am$ 'ɐ̃ʊ̃
    [aáâ]m(?=[pb]) 'ɐ̃m
    [eéê]m(?=[pb]) 'Am
    [ií]m(?=[pb]) 'im
    [oóô]m(?=[pb]) 'om
    [uú]m(?=[pb]) 'ũm
    [aáâ][nm](?![$VOWELS]|h) 'ɐ̃ŋ
    ens$ 'Aŋs
    ém$ 'Aŋ
    em$ 'Aŋ
    [eéê][nm](?![$VOWELS]|h) 'Aŋ
    [ií][nm](?![$VOWELS]|h) 'iŋ
    [oóô][nm](?![$VOWELS]|h) 'oŋ
    [uú][nm](?![$VOWELS]|h) 'ũŋ
    â(?=[nm]) 'ɐ̃
    a(?=n?[nm][$VOWELS]|nh) 'ɐ̃|æ
    as?$ @a
    ei 'A
    éi 'ɛɪ
    ai(?!n) 'I
    [oó]i 'oɪ
    ui 'uj
    au 'W
    [eê]u 'eʊ
    éu 'ɛʊ
    ou 'ow
    iu 'iʊ
    [aáàâ] 'a
    é 'ɛ
    es$ ys
    e$ 'y
    [eê] 'e
    i(?=[aeoáéóãõô]) 'i|j
    [ií] 'i
    os?$ @
    ó 'ɔ
    [oô] 'o
    u(?=[aeoiáéó]) 'u|w
    [uúü] 'u
    b b
    f f
    k k
    m m
    n n
    p p
    v v
    w w
    y 'i
    """.replace("as?$ @a", "as$ 'æs\n    a$ 'æ").replace("os?$ @", "os$ 'ʊs\n    o$ 'ʊ"),
) {
    override val weak = (
        "a ao aos as com da das de do dos e em eu lhe me na nas no nos o os ou para pela pelo por que se sem seu sua te um uma tem como mas foi estou está são sou ser ter temos pra até"
        ).split(' ').toSet()
    override val decimalPoint = "vírgula"
    override val signs = mapOf('%' to "por cento", '€' to "euros", '$' to "reais", '&' to "e", '+' to "mais")
    override val numbers = { n: Long ->
        thousands(
            n, ::small,
            { if (it == 1) "mil" else small(it) + " mil" },
            { if (it == 1) "um milhão" else small(it) + " milhões" },
        )
    }

    private fun small(n: Int): String = when {
        n < 20 -> UNITS[n]
        n < 100 -> TENS[n / 10 - 2] + if (n % 10 == 0) "" else " e " + UNITS[n % 10]
        n == 100 -> "cem"
        else -> HUNDREDS[n / 100 - 1] + if (n % 100 == 0) "" else " e " + small(n % 100)
    }

    override fun exception(word: Word): String? = WORDS[word.text]

    override fun stress(word: String): Int {
        word.indexOfFirst { it in "áéíóúâêô" }.let { if (it >= 0) return it }
        word.indexOfLast { it in "ãõ" }.let { if (it >= 0) return it }
        val vowels = word.indices.filter { i ->
            val c = word[i]
            val before = word.getOrNull(i - 1)
            val after = word.getOrNull(i + 1)
            val silent = c == 'u' && before != null && before in "qg" && after != null && after in "eiao"
            val glide = c in "iu" && (before != null && before in "aeo" || before == 'u' && c == 'i' && word.getOrNull(i - 2)?.let { it in "qg" } != true)
            val rising = c in "iu" && after != null && after in "aeo" && i + 1 < word.lastIndex && !word.endsWith("s")
            c in "aeiou" && !silent && !glide && !rising
        }
        if (vowels.isEmpty()) return word.indexOfFirst { it in "iuy" }
        val open = Regex("([aeo]s?|[ae]m|ens)$").containsMatchIn(word) && vowels.last() >= word.length - 3
        return if (open && vowels.size > 1) vowels[vowels.size - 2] else vowels.last()
    }

    private companion object {
        /** Frequent words with an open vowel or another surprise. */
        val WORDS: Map<String, String> = (
            "é 'ɛ;muito mw'iŋtʊ;muita mw'iŋtæ;muitos mw'iŋtʊs;muitas mw'iŋtæs;ao W;aos Ws;ela 'ɛlæ;elas 'ɛlæs;agora aɡ'ɔɾæ;pode p'ɔʤy;quer k'ɛr;certo s'ɛɾətʊ;" +
                "certa s'ɛɾətæ;hoje 'oʒy;nossa n'ɔsæ;nosso n'ɔsʊ;essa 'ɛsæ;esta 'ɛstæ;era 'ɛɾæ;mulher mulj'ɛr;melhor melj'ɔr;" +
                "maior mI'ɔr;pior pi'ɔr;porta p'ɔɾətæ;hora 'ɔɾæ;horas 'ɔɾæs;perto p'ɛɾətʊ;terra t'ɛxæ;guerra ɡ'ɛxæ;festa f'ɛstæ;" +
                "bela b'ɛlæ;belo b'ɛlʊ;morte m'ɔɾəʧy;forte f'ɔɾəʧy;sorte s'ɔɾəʧy;resposta xesp'ɔstæ;escola esk'ɔlæ;copo k'ɔpʊ;" +
                "mas m'as;táxi t'aksi;próximo pr'ɔsimʊ;próxima pr'ɔsimæ;exemplo ez'Amplʊ"
            ).split(';').associate { it.substringBefore(' ') to it.substringAfter(' ').replace('\'', 'ˈ') }

        val UNITS = (
            "zero um dois três quatro cinco seis sete oito nove dez onze doze treze quatorze quinze dezesseis dezessete dezoito " +
                "dezenove"
            ).split(' ')
        val TENS = "vinte trinta quarenta cinquenta sessenta setenta oitenta noventa".split(' ')
        val HUNDREDS = "cento duzentos trezentos quatrocentos quinhentos seiscentos setecentos oitocentos novecentos".split(' ')
    }
}
