package com.vinext.voice.g2p

/** French, with the usual liaisons. */
class FrenchG2p : RuleG2p(
    """
    eaux?$ 'o
    eau 'o
    aux?$ 'o
    au(?=r) 'ɔ
    au 'o
    oê w'a
    oi(ent|es?|x|s|t|gts?|ds?)?$ w'a
    oin(?![$VOWELS]|n) w'ɛ̃
    oi w'a
    oy(?=[$VOWELS]) waj
    ouill 'uj
    ouil$ 'uj
    euill 'œj
    [eu]*euil$ 'œj
    ueill 'œj
    ueil$ 'œj
    œil 'œj
    aill 'aj
    ail$ 'aj
    eill 'ɛj
    eil$ 'ɛj
    (?<=[bcdfghjklmnpqrstv])ill(?=[$VOWELS]) 'ij
    (ai|aî|ei)ne 'ɛn
    (ai|ei)(n|m)(?![$VOWELS]|n|m) 'ɛ̃
    ai(ent|es?|s|t|ts|x)$ 'ɛ
    aî 'ɛ
    ai 'ɛ
    ay(?=[$VOWELS]) 'ɛj
    ay 'ɛ
    ei 'ɛ
    ey(?=[$VOWELS]) 'ɛj
    ^oui$ w'i
    ien(?=t$) j'ɛ̃
    ies?$ 'i
    xc(?=[eiéè]) ks
    ^désol dezɔl
    (?<=s)tion tj'ɔ̃
    tion sj'ɔ̃
    ti(?=el|eux|aire) s
    i[eé]n(?![$VOWELS]|n) j'ɛ̃
    ien(?=t$) j'ɛ̃
    (?<=[éy])en(?![$VOWELS]|n) 'ɛ̃
    emm(?=ent$) 'am
    amm(?=ent$) 'am
    ^e(n|m)(?=m|n|h) 'ɑ̃
    (a|e|â)(n|m)(?![$VOWELS]|n|m|h) 'ɑ̃
    (i|y|î)(n|m)(?![$VOWELS]|n|m|h) 'ɛ̃
    (o)(n|m)(?![$VOWELS]|n|m|h) 'ɔ̃
    u(n|m)(?![$VOWELS]|n|m|h) 'œ̃
    ou(?=[aiéeè][a-zé]) w
    (ou|où|oû) 'u
    œu(?=[flrvb]) 'œ
    œu 'ø
    œ 'e
    eû 'ø
    eu(?=[flrvbg][a-z]*|n$|ne$|ple) 'œ
    eu 'ø
    é(es?)?$ 'e
    é 'e
    [èêë] 'ɛ
    (?<=[^$VOWELS].|[$VOWELS].|..)er$ 'e
    er$ 'ɛʁ
    ez$ 'e
    et$ 'ɛ
    ets$ 'ɛ
    (?<=[$VOWELS]..|[$VOWELS].|[$VOWELS])es$
    es$ 'e
    (?<=[$VOWELS]...|[$VOWELS]..|[$VOWELS].|[$VOWELS])e$
    e$ 'ə
    e(?=([bcdfglmnprstz])\1) 'ɛ
    e(?=x) 'ɛ
    e(?=[cflr]$) 'ɛ
    e(?=[rlcsptgb][bcdfgjklmnpqstvz]) 'ɛ
    (?<=[$VOWELS][bcdfgklmnprstv])e(?=[bcdfgklmnprstv][$VOWELS])
    ge(?=[aoâôu]) ʒ
    e 'ə
    [aàâ] 'a
    i(?=[$VOWELS]) j
    [iîï] 'i
    y(?=[$VOWELS]) j
    y 'i
    ô 'o
    o(?=t$|ts$|s$|p$|$) 'o
    o(?=s[$VOWELS]) 'o
    o 'ɔ
    gu(?=[eiéèêy]) ɡ
    qu k
    [uûùü] 'y
    gn ɲ
    g(?=[eiéèêyî]) ʒ
    gg ɡ
    g$
    g ɡ
    sch ʃ
    ch(?=r|œ|l) k
    ch ʃ
    ph f
    th t
    h
    cc(?=[eiéè]) ks
    sc(?=[eiéèêy]) s
    c(?=[eiéèêyî]) s
    ç s
    cqu k
    cc k
    ck k
    (?<=n)c$
    ct$ kt
    c k
    (?<=[$VOWELS])s(?=[$VOWELS]) z
    ss s
    (?<=[^$VOWELS]|[$VOWELS])s$
    s s
    (?<=x)x
    ^x ɡz
    (?<=^e)x(?=[$VOWELS]) ɡz
    x$
    x ks
    z$
    z z
    j ʒ
    q k
    (tts?|ts?|ds?|ps?|ld|lt)$
    (?<=m)bs?$
    tt t
    t t
    dd d
    d d
    pp p
    pt(?=$) 
    p p
    ff f
    f f
    ll l
    l l
    mm m
    m m
    nn n
    n n
    rr ʁ
    r ʁ
    bb b
    b b
    k k
    v v
    w w
    """,
) {
    override val weak = (
        "à au aux ce ces cet cette d dans de des du elle elles en est et il ils j je l la le les leur leurs lui ma me mes mon n " +
            "ne nos notre nous on ou où par pour qu que qui s sa se ses si son sont sous sur t ta te tes ton tu un une vos votre " +
            "vous y très"
        ).split(' ').toSet()
    override val decimalPoint = "virgule"
    override val signs = mapOf('%' to "pour cent", '€' to "euros", '$' to "dollars", '&' to "et", '+' to "plus")
    override val numbers = { n: Long ->
        thousands(
            n, ::small,
            { if (it == 1) "mille" else small(it) + " mille" },
            { if (it == 1) "un million" else small(it) + " millions" },
        )
    }

    private fun small(n: Int): String = when {
        n < 17 -> UNITS[n]
        n < 20 -> "dix " + UNITS[n - 10]
        n < 70 -> TENS[n / 10 - 2] + when (n % 10) {
            0 -> ""
            1 -> " et un"
            else -> " " + UNITS[n % 10]
        }
        n < 80 -> "soixante " + (if (n == 71) "et " else "") + small(n - 60)
        n < 100 -> "quatre vingt" + if (n == 80) "" else " " + small(n - 80)
        else -> (if (n < 200) "" else UNITS[n / 100] + " ") + "cent" + if (n % 100 > 0) " " + small(n % 100) else if (n > 100) "s" else ""
    }

    override fun exception(word: Word): String? {
        val t = word.text
        WORDS[t]?.let { return it }
        val at = t.indexOf('\'')
        if (at in 1 until t.lastIndex) {
            val first = t.substring(0, at)
            val rest = t.substring(at + 1)
            return (ELIDED[first] ?: apply(first, -1)) + (WORDS[rest] ?: verb(rest, null) ?: apply(rest, stress(rest)))
        }
        return verb(t, word.before)
    }

    /** The silent plural ending of verbs: ils parlent, but souvent. */
    private fun verb(t: String, before: Word?): String? {
        if (!t.endsWith("ent") || t.endsWith("aient") || t.endsWith("oient") || t.length < 5) return null
        val plural = before?.text in THEY && !t.endsWith("ment") || VERB_ENDING.containsMatchIn(t)
        if (!plural) return null
        val stem = t.dropLast(2)
        return apply(stem, stress(stem))
    }

    override fun link(word: Word, sound: String): String {
        val before = word.before?.text?.substringAfterLast('\'') ?: return " $sound"
        val open = word.text[0] in VOWELS || (word.text[0] == 'h' && word.text !in ASPIRATED)
        if (!word.linked || !open || word.text in setOf("et", "ou", "oui", "onze", "un", "y")) return " $sound"
        return when (before) {
            in LINK_Z -> "z $sound"
            in LINK_N -> "n $sound"
            in LINK_T -> "t $sound"
            else -> " $sound"
        }
    }

    override fun stress(word: String): Int {
        // The last vowel that is heard.
        val spoken = word.replace(Regex("(?<=[$VOWELS].{0,20}[^$VOWELS])(es?|ent(?<=aient|oient))$"), "")
            .replace(Regex("(?<=[éiuo])es?$"), "")
        return spoken.indexOfLast { it in VOWELS }
    }

    private companion object {
        val THEY = setOf("ils", "elles", "qui", "se")
        val VERB_ENDING = Regex("(èrent|[iu]rent|ssent|nnent|(?<!ce)llent|ttent|ivent|isent|uent|vrent|rtent|osent|ulent|ndent|gnent|lisent|chent|euvent|pellent|cevent|aitent)$")
        val LINK_Z = "les des mes tes ses ces nos vos leurs nous vous ils elles aux deux trois six dix très dans sans chez sous plus quelques plusieurs cents".split(' ').toSet()
        val LINK_N = "un en on mon ton son bien aucun rien".split(' ').toSet()
        val LINK_T = "est sont quand petit grand tout cet vingt cent font vont ont fait".split(' ').toSet() - "cet"
        val ASPIRATED = (
            "haut haute hauts hautes hauteur héros hors huit honte hasard hache haine hall halte hamster handicap hanche haricot " +
                "haricots harpe hâte hausse hérisson heurter hibou hiboux hockey homard hollande hongrie housse hurler hutte onze"
            ).split(' ').toSet()
        val ELIDED = mapOf(
            "c" to "s", "d" to "d", "j" to "ʒ", "l" to "l", "m" to "m", "n" to "n", "s" to "s", "t" to "t", "qu" to "k",
            "jusqu" to "ʒysk", "lorsqu" to "lɔʁsk", "puisqu" to "pyisk", "quelqu" to "kɛlk", "presqu" to "pʁɛsk",
        )
        val WORDS: Map<String, String> = (
            "que k'ə;quelque k'ɛlkə;quelques k'ɛlkə;maintenant mɛ̃tn'ɑ̃;as 'a;exemple ɛɡz'ɑ̃pl;exemples ɛɡz'ɑ̃pl;rien ʁi'ɛ̃;est 'ɛ;et 'e;aiment 'ɛm;patient pasj'ɑ̃;savent s'av;les l'e;des d'e;mes m'e;tes t'e;ses s'e;ces s'e;ai 'e;monsieur məsj'ø;messieurs mesj'ø;madame mad'am;" +
                "femme f'am;femmes f'am;fils f'is;eu 'y;ville v'il;villes v'il;village vil'aʒ;mille m'il;millions milj'ɔ̃;million milj'ɔ̃;" +
                "tranquille tʁɑ̃k'il;tranquillement tʁɑ̃kilm'ɑ̃;temps t'ɑ̃;corps k'ɔʁ;six s'is;dix d'is;soixante swas'ɑ̃t;euro øʁ'o;euros øʁ'o;europe øʁ'ɔp;sept s'ɛt;huit y'it;neuf n'œf;" +
                "vingt v'ɛ̃;hier j'ɛʁ;mer m'ɛʁ;cher ʃ'ɛʁ;chers ʃ'ɛʁ;fer f'ɛʁ;fier fj'ɛʁ;enfer ɑ̃f'ɛʁ;hiver iv'ɛʁ;super syp'ɛʁ;" +
                "automne ot'ɔn;pays pe'i;aujourd'hui oʒuʁdy'i;second səɡ'ɔ̃;seconde səɡ'ɔ̃d;secondes səɡ'ɔ̃d;août 'ut;œufs 'ø;" +
                "faisait fəz'ɛ;faisons fəz'ɔ̃;faisais fəz'ɛ;examen eɡzam'ɛ̃;sens s'ɑ̃s;ours 'uʁs;mars m'aʁs;bus b'ys;os 'ɔs;" +
                "ok ok'e;gars ɡ'a;lui ly'i;suis sy'i;puis py'i;nuit ny'i;bruit bʁy'i;cuisine kyiz'in;sud s'yd;net n'ɛt;sept s'ɛt;" +
                "avec av'ɛk;donc d'ɔ̃k;parc p'aʁk;sac s'ak;chef ʃ'ɛf;tous t'us;client klij'ɑ̃;clients klij'ɑ̃;cent s'ɑ̃;gentil ʒɑ̃t'i;" +
                "chaos ka'o;chœur k'œʁ;orchestre ɔʁk'ɛstʁ;technique tɛkn'ik;album alb'ɔm;maximum maksim'ɔm;ici is'i;" +
                "ville v'il;sœur s'œʁ;cœur k'œʁ;yeux j'ø;alcool alk'ɔl;football futb'ol;week wˈik;end 'ɛnd;est-ce 'ɛs"
            ).split(';').associate { it.substringBefore(' ') to it.substringAfter(' ').replace('\'', 'ˈ') } +
            ("aujourd'hui" to "oʒuʁdyˈi")

        val UNITS = (
            "zéro un deux trois quatre cinq six sept huit neuf dix onze douze treize quatorze quinze seize"
            ).split(' ')
        val TENS = "vingt trente quarante cinquante soixante".split(' ')
    }
}
