package com.vinext.voice.g2p

/** Hindi in Devanagari. */
class HindiG2p : RuleG2p("") {

    override val weak = "का की के को में से पर हम तुम आप यह वह ये वे मैं मुझे हो रहा रहे रही मेरा मेरे मेरी जो है हैं हूँ और भी ही तो कि ने था थी थे".split(' ').toSet()
    override val decimalPoint = "दशमलव"
    override val signs = mapOf('%' to "प्रतिशत", '₹' to "रुपये", '$' to "डॉलर", '&' to "और", '+' to "प्लस")
    override val numbers = { n: Long -> number(n) }

    override fun stress(word: String) = -1

    override fun exception(word: Word): String = WORDS[word.text] ?: speak(word.text)

    /** लाख and करोड़ count in hundreds above a thousand. */
    private fun number(n: Long): String = when {
        n < 100 -> UNITS[n.toInt()]
        else -> {
            val (unit, name) = when {
                n < 1000 -> 100L to "सौ"
                n < 100_000 -> 1000L to "हज़ार"
                n < 10_000_000 -> 100_000L to "लाख"
                else -> 10_000_000L to "करोड़"
            }
            number(n / unit) + " " + name + if (n % unit == 0L) "" else " " + number(n % unit)
        }
    }

    private class Sound(val text: String, val vowel: Boolean, val schwa: Boolean = false, var nasal: Boolean = false)

    private fun speak(raw: String): String {
        val word = raw.replace("\u200C", "").replace("\u200D", "")
        val sounds = ArrayList<Sound>()
        var i = 0
        while (i < word.length) {
            val c = word[i]
            val dotted = word.getOrNull(i + 1) == '\u093C'
            val consonant = (if (dotted) DOTTED[c] else null) ?: CONSONANTS[c]
            when {
                consonant != null -> {
                    if (dotted) i++
                    sounds += Sound(consonant, false)
                    val next = word.getOrNull(i + 1)
                    if (next == '्') i++ else if (next == null || next !in SIGNS) sounds += Sound("ə", true, schwa = true)
                }
                c in SIGNS || c in VOWEL_LETTERS -> sounds += Sound((SIGNS[c] ?: VOWEL_LETTERS[c])!!, true)
                c == 'ँ' || c == 'ं' -> {
                    val next = word.getOrNull(i + 1)
                    val stop = next?.let { n -> NASALS.entries.firstOrNull { n in it.key }?.value }
                    val long = sounds.lastOrNull()?.text?.let { it.endsWith('ː') } == true
                    if (c == 'ं' && stop != null && !long) {
                        // Only a short अ keeps the consonant: सुंदर has a nasal vowel.
                        if (sounds.lastOrNull()?.text == "ə") sounds += Sound(stop, false) else sounds.lastOrNull()?.nasal = true
                    } else {
                        sounds.lastOrNull()?.nasal = true
                    }
                }
                c == 'ः' -> sounds += Sound("h", false)
            }
            i++
        }
        // The inherent vowel is silent at the end, and between V C _ C V.
        if (sounds.size > 2 && sounds.last().schwa) sounds.removeAt(sounds.lastIndex)
        var k = sounds.size - 3
        while (k >= 2) {
            if (sounds[k].schwa && !sounds[k].nasal && !sounds[k - 1].vowel && sounds[k - 2].vowel &&
                !sounds[k + 1].vowel && sounds.getOrNull(k + 2)?.vowel == true
            ) {
                sounds.removeAt(k)
                k--
            }
            k--
        }
        val vowels = sounds.indices.filter { sounds[it].vowel }
        fun heavy(v: Int) = sounds[v].text.endsWith('ː') || v + 2 < sounds.size && !sounds[v + 1].vowel && !sounds[v + 2].vowel
        // The last heavy syllable, but not an open one at the end; else the first.
        val stressed = vowels.lastOrNull { heavy(it) && it < sounds.lastIndex } ?: vowels.firstOrNull()
        return sounds.withIndex().joinToString("") { (n, s) ->
            val text = when {
                s.text == "ə" && n == stressed -> "ʌ"
                s.text == "iː" && n == sounds.lastIndex -> "i"
                else -> s.text
            }
            val nasal = if (!s.nasal) text else text.removeSuffix("ː").replace('ɪ', 'i').replace('ʊ', 'u') + "\u0303" + if (text == "eː") "ː" else ""
            when {
                n != stressed -> nasal
                // ऋ
                nasal[0] == 'ɾ' -> "ɾˈ" + nasal.drop(1)
                else -> "ˈ$nasal"
            }
        }.replace("ccʰ", "cʰcʰ").replace("ddʰ", "dʰː").replace(DOUBLE, "$1ːj")
    }

    private companion object {
        val DOUBLE = Regex("([kpt])j")

        fun pairs(s: String) = s.split(' ').associate { it[0] to it.substring(1) }

        val CONSONANTS = pairs(
            "कk खkʰ गɡ घɡʰ ङŋ चc छcʰ जɟ झɟʰ ञɲ टʈ ठʈʰ डɖ ढɖʰ णɳ तt थtʰ दd धdʰ नn पp फpʰ बb भbʰ मm यj रɾ लl वʋ शʃ षʂ सs हh ळɭ",
        )
        val DOTTED = pairs("कq खx गɣ जz फf डr. ढr.h यj")
        val VOWEL_LETTERS = pairs("अə आaː इɪ ईiː उʊ ऊuː ऋɾɪ एeː ऐɛː ओoː औɔː ऑɔ ऍɛ")
        val SIGNS = pairs("ाaː िɪ ीiː ुʊ ूuː ृɾɪ ेeː ैɛː ोoː ौɔː ॉɔ ॅɛ")
        val NASALS = mapOf("कखगघ" to "ŋ", "चछजझ" to "ɲ", "टठडढ" to "ɳ", "तथदधनसश" to "n", "पफबभम" to "m")

        /** Endings that lost their sound. */
        val WORDS = mapOf(
            "यह" to "jˈəh", "वह" to "ʋˈəh", "और" to "ˈɔːɾ", "है" to "hɛː", "हैं" to "hɛ̃", "में" to "mẽː", "कि" to "kɪ", "तक" to "tək", "न" to "nˈə",
        )

        val UNITS = (
            "शून्य एक दो तीन चार पाँच छह सात आठ नौ दस ग्यारह बारह तेरह चौदह पंद्रह सोलह सत्रह अठारह उन्नीस बीस इक्कीस बाईस तेईस चौबीस पच्चीस " +
                "छब्बीस सत्ताईस अट्ठाईस उनतीस तीस इकतीस बत्तीस तैंतीस चौंतीस पैंतीस छत्तीस सैंतीस अड़तीस उनतालीस चालीस इकतालीस बयालीस तैंतालीस चौवालीस " +
                "पैंतालीस छियालीस सैंतालीस अड़तालीस उनचास पचास इक्यावन बावन तिरपन चौवन पचपन छप्पन सत्तावन अट्ठावन उनसठ साठ इकसठ बासठ तिरसठ चौंसठ " +
                "पैंसठ छियासठ सड़सठ अड़सठ उनहत्तर सत्तर इकहत्तर बहत्तर तिहत्तर चौहत्तर पचहत्तर छिहत्तर सतहत्तर अठहत्तर उनासी अस्सी इक्यासी बयासी तिरासी " +
                "चौरासी पचासी छियासी सत्तासी अट्ठासी नवासी नब्बे इक्यानवे बानवे तिरानवे चौरानवे पचानवे छियानवे सत्तानवे अट्ठानवे निन्यानवे"
            ).split(' ')
    }
}
