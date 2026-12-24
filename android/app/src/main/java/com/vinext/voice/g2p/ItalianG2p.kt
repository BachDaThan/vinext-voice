package com.vinext.voice.g2p

/** Italian. */
class ItalianG2p : RuleG2p(
    """
    ^gli$ ʎɪ
    gli(?=[aeouàèéòù]) ʎ
    gli ʎ'ɪ
    gn ɲ
    ^sci(?=[aou]) ʃ
    sci(?=[aouàòù]) ʃ
    sc(?=[eièéì]) ʃ
    cch kː
    cq kː
    cci(?=[aouàòù]) ʧː
    cc(?=[eièéì]) ʧː
    cc kː
    ch k
    ci(?=[aouàòù]) ʧ
    c(?=[eièéì]) ʧ
    c k
    ggh ɡː
    ggi(?=[aouàòù]) ʤː
    gg(?=[eièéì]) ʤː
    gg ɡː
    gh ɡ
    gi(?=[aouàòù]) ʤ
    g(?=[eièéì]) ʤ
    g ɡ
    ^qui$ kw'i
    qu kw
    q k
    zz ʦː
    ^z ʣ
    z ʦ
    ss S
    (?<=[aeiouàèéìòù])s(?=[aeiouàèéìòù]) z
    s(?=[bdglmnrv]) z
    s s
    bb bː
    dd dː
    ff fː
    ll ll
    mm mm
    nn nn
    pp pː
    rr rr
    tt tː
    vv vv
    h
    n(?=g[^ei]) ŋ
    i(?=[aeouàèéòù]) 'i|j
    ai$ 'aj|aj
    ei$ 'ɛi|ej
    (?<=[aeoàèéòù]|[^q]u)i j
    (?<!q)uo ʊ'ɔ
    u(?=[aeioàèéòì]) 'u|w
    au(?![aeiou]) 'aʊ
    eu(?![aeiou]) 'ɛʊ
    [aà] 'a
    [eé] 'e
    è 'ɛ
    ì 'i
    (?<=^[^aeiou]{0,3})i$ 'i
    i$ 'ɪ
    i 'i
    o 'o
    [òó] 'ɔ
    [uù] 'u
    j j
    x ks
    y 'i
    w w
    r r
    b b
    d d
    f f
    k k
    l l
    m m
    n n
    p p
    t t
    v v
    """,
) {
    override val weak = (
        "è a ad al allo alla ai agli alle che chi ci col con da dal dalla dai dagli dalle dello della dei degli delle del di e " +
            "ed gli i il in la le li lo ma mi ne nel nella nei negli nelle non o per se si su sul sulla sui sulle ti tra fra " +
            "un una uno vi l d c n s m t v dell all nell sull dall quell"
        ).split(' ').toSet()
    override val decimalPoint = "virgola"
    override val signs = mapOf('%' to "per cento", '€' to "euro", '$' to "dollari", '&' to "e", '+' to "più")
    override val numbers = { n: Long ->
        thousands(
            n, ::small,
            { if (it == 1) "mille" else small(it) + "mila" },
            { if (it == 1) "un milione" else small(it) + " milioni" },
        )
    }

    private fun small(n: Int): String = when {
        n < 20 -> UNITS[n]
        n < 100 -> {
            val tens = TENS[n / 10 - 2]
            if (n % 10 == 0) tens else (if (n % 10 == 1 || n % 10 == 8) tens.dropLast(1) else tens) + UNITS[n % 10]
        }
        else -> (if (n < 200) "" else UNITS[n / 100]) + "cento" + if (n % 100 == 0) "" else small(n % 100)
    }

    override fun exception(word: Word): String? {
        val t = word.text
        val at = t.indexOf('\'')
        if (at in 1 until t.lastIndex) {
            // l'acqua, dell'amico: one word for the ear.
            val first = apply(t.substring(0, at), -1)
            return first + (OPEN[t.substring(at + 1)] ?: t.substring(at + 1).let { apply(it, stress(it)) })
        }
        return OPEN[t]
    }

    override fun stress(word: String): Int {
        word.indexOfFirst { it in "àèéìòù" }.let { if (it == word.lastIndex) return it }
        val vowels = word.indices.filter { i ->
            val c = word[i]
            val next = word.getOrNull(i + 1)
            // i and u next to another vowel; "gli", "cia", "gio" only spell the consonant.
            val glide = (c == 'i' || c == 'u') && ((next != null && next in "aeouàèéòù" && i + 1 < word.lastIndex) ||
                (next != null && next in "aeou" && i > 0 && (word[i - 1] in "cgq" || word.startsWith("gl", i - 2) || i + 1 == word.lastIndex && vowelsBefore(word, i) > 0)) ||
                (i > 0 && word[i - 1] in "aeo"))
            c in "aeiouàèéìòùy" && !glide
        }
        if (vowels.isEmpty()) return word.indexOfFirst { it in "iu" }
        // vorrei, signor, aver
        if (word.last() !in "aeou" && (word.last() != 'i' || vowels.last() < word.lastIndex)) return vowels.last()
        val late = vowels.size > 2 && word !in FLAT && (LATE.containsMatchIn(word) || word in EARLY)
        return vowels[maxOf(0, vowels.size - if (late) 3 else 2)]
    }

    private fun vowelsBefore(word: String, i: Int) = (0 until i).count { word[it] in "aeiou" && !(word[it] == 'u' && it > 0 && word[it - 1] == 'q') }

    private companion object {
        /** Endings stressed on the third syllable from the end. */
        val LATE = Regex(
            "(ssim[oaie]|bil[ei]|(?<![aiou])ic[oai]|ich[ei]|ologi|ograf[oaie]|ometr[oi]|evol[ei]|" +
                "[aeiou][bcdfglmnprstvz]ol[oaie]|(?<!an)tic[oai]|agin[ei]|udin[ei]|edin[ei]|omin[ie]|" +
                "[^aeiou](an|on)o|gliono|gono|iscono|ssero|ttero|[ai]rono|evano|avano|ivano|rebbero|dere|ndere|ggere|ncere|vere|" +
                "vivere|idere|ettere|rrere|gnere|gliere|scere|sere|mpere|" +
                "ndosi|andol[oaie]|endol[oaie]|tel[oaie]|mel[oaie]|cel[oaie]|sel[oaie])$",
        )
        val FLAT = (
            "vedere avere sapere potere volere dovere tenere cadere sedere piacere tacere godere rimanere temere mistero severo " +
                "sincero intero pensiero mano piano umano americano italiano romano lontano sano vano invano strano villano nono " +
                "dono sono buono suono tuono perdono abbandono telefono nemico nemici amico amici antico antichi fatico fatica " +
                "vicino scuola parola figliola tedesco capitano artigiano cristiano veneziano napoletano siciliano piacevano " +
                "carico amica formica antica nemica dica dico"
            ).split(' ').toSet() - setOf("telefono", "carico")
        val EARLY = (
            "essere tavola tavolo popolo piccolo piccola piccoli piccole secolo angolo titolo numero numeri camera lettera macchina " +
                "macchine medico medici musica giovane giovani ordine ordini uomini donnola opera opere ultimo ultima ultimi ultime " +
                "prossimo prossima subito dopo solito solita insolito anima anime origine immagine immagini vergine termine termini " +
                "unico unica pubblico zucchero albero alberi isola isole pagina pagine favola regola regole ospite ospiti " +
                "interesse zingaro povero povera poveri camicia genere generi cenere polvere vendere credere leggere scrivere " +
                "prendere mettere chiudere vivere ridere correre rendere perdere vincere nascere crescere conoscere succedere " +
                "scendere rispondere decidere uccidere ricevere permettere promettere smettere piangere spingere rompere " +
                "telefono carico nuvola nuvole scatola scatole fragola pentola fabbrica fabbriche principe principessa sabato domenica " +
                "attimo minimo massimo pericolo pericoli spettacolo ostacolo miracolo articolo circolo muscolo veicolo " +
                "possono devono vogliono dicono fanno sanno vengono tengono credono vedono mettono prendono vivono " +
                "stupido stupida stupidi rapido timido liquido umido gelido solido acido brivido valido splendido splendida " +
                "facile difficile facili difficili utile inutile simile fragile giovani semplici semplice codice complice vertice " +
                "indice radice forbice pollice giudice dodici undici tredici quattordici quindici sedici indagine " +
                "sillaba lacrima lacrime vittima vittime dollaro dollari cinema telefoni compito compiti credito debito merito " +
                "limite limiti vomito spirito spiriti esercito visita abito abiti abitano capita lascito"
            ).split(' ').toSet()

        /** Words with an open e or o, or another surprise. */
        val OPEN: Map<String, String> = (
            "è ɛ;c'è ʧ'ɛ;cosa k'ɔza;cose k'ɔze;no n'ɔ;ho 'ɔ;so s'ɔ;bene b'ɛne;sei s'ɛi;lui l'ui;cui k'uj;fui f'uj;lei l'ɛi;era 'ɛra;essere 'ɛSere;" +
                "poi p'ɔj;tempo t'ɛmpo;niente nj'ɛnte;sempre s'ɛmpre;cioè ʧo'ɛ;però per'ɔ;può pw'ɔ;uomo ʊ'ɔmo;buono bʊ'ɔno;" +
                "buona bʊ'ɔna;fuori fʊ'orɪ;cuore kʊ'ɔre;nuovo nʊ'ɔvo;nuova nʊ'ɔva;donna d'ɔnna;donne d'ɔnne;notte n'ɔtːe;" +
                "parola par'ɔla;parole par'ɔle;posto p'osto;prego pr'ɛɡo;ecco 'ɛkːo;gente ʤ'ɛnte;terra t'ɛrra;testa t'ɛsta;" +
                "guerra ɡw'ɛrra;storia st'ɔrja;scuola skw'ɔla;occhi 'ɔkːɪ;oggi 'ɔʤːɪ;morto m'ɔrto;morte m'ɔrte;porta p'ɔrta;" +
                "vuoi vʊ'ɔi;puoi pʊ'ɔi;noi n'oi;voi v'oi;paura pa'ʊra;proprio pr'ɔprio;proprie pr'ɔprie;davvero davv'ero;ok ok'ɛi;ancora ank'ora;posso p'ɔSo;tutti t'utːɪ;piano pj'ano;io 'io;mio m'io;mia m'ia;tuo t'uo;tua t'ua;tuoi tʊ'ɔi;suoi sʊ'ɔi;suo s'uo;sua s'ua;zio ʣ'io;" +
                "dio d'io;sette s'ɛtːe;dieci dj'ɛʧɪ;certo ʧ'ɛrto;aspetta asp'ɛtːa;bello b'ɛllo;bella b'ɛlla;" +
                "chiesa kj'ɛza;adesso ad'ɛSo;presto pr'ɛsto;fratello frat'ɛllo;sorella sor'ɛlla;piede pj'ɛde;ieri j'ɛrɪ;" +
                "farmacia farmaʧ'ia;polizia poliʦ'ia;energia enerʤ'ia;magia maʤ'ia;bugia buʤ'ia;compagnia kompaɲ'ia"
            ).split(';').associate { it.substringBefore(' ') to it.substringAfter(' ').replace('\'', 'ˈ') }

        val UNITS = (
            "zero uno due tre quattro cinque sei sette otto nove dieci undici dodici tredici quattordici quindici sedici " +
                "diciassette diciotto diciannove"
            ).split(' ')
        val TENS = "venti trenta quaranta cinquanta sessanta settanta ottanta novanta".split(' ')
    }
}
