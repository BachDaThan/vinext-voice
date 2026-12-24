package com.vinext.voice.g2p

import com.vinext.voice.TestIo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer

/** The languages that are read by spelling rules. */
class RuleG2pTest {

    private val g2p = IntlG2p { TestIo.asset(it).readBytes() }

    private fun check(lang: String, text: String, sounds: String) =
        assertEquals(text, Normalizer.normalize(sounds, Normalizer.Form.NFD), g2p.forLanguage(lang).convert(text))

    @Test
    fun spanish() {
        check("es", "¿Cómo estás hoy? La guerra terminó ayer.", "kˈomo estˈas ˈoɪ? la ɣˈera teɾminˈo aʝˈeɾ.")
        check("es", "El niño quiere jugar cerca de Huelva.", "el nˈiɲo kjˈeɾe xuɣˈaɾ θˈeɾka ðe wˈelβa.")
        check("es", "Cuesta 1.230 euros.", "kwˈesta mˈil dosθjˈɛntos tɾˈAnta ˈeʊɾos.")
    }

    @Test
    fun italian() {
        check("it", "La città è bellissima.", "la ʧitːˈa ɛ bellˈiSima.")
        check("it", "Vorrei un bicchiere d'acqua, per favore.", "vorrˈɛi un bikːjˈere dˈakːwa, per favˈore.")
        check("it", "28 amici", "ventˈotːo amˈiʧɪ")
    }

    @Test
    fun portuguese() {
        check("pt-BR", "Olá, tudo bem com você?", "olˈa, tˈudʊ bˈAŋ koŋ vosˈe?")
        check("pt-BR", "Os homens trabalham muito.", "ʊs ˈomAŋs trabˈaljɐ̃ʊ̃ mwˈiŋtʊ.")
        check("pt-BR", "31", "trˈiŋtæ y ũŋ")
    }

    @Test
    fun french() {
        check("fr", "Les hommes travaillent beaucoup.", "lez ˈɔm tʁavˈaj bokˈu.")
        check("fr", "Ils parlent souvent.", "il pˈaʁl suvˈɑ̃.")
        check("fr", "Bonjour, s'il vous plaît.", "bɔ̃ʒˈuʁ, sˈil vu plˈɛ.")
        check("fr", "200 euros", "dˈø sˈɑ̃z øʁˈo")
    }

    @Test
    fun hindi() {
        check("hi", "आज मौसम बहुत अच्छा है।", "ˈaːɟ mˈɔːsəm bˈʌhʊt ˈʌcʰcʰaː hɛː.")
        check("hi", "लड़का किताब पढ़ रहा है।", "lˈʌr.kaː kɪtˈaːb pˈʌr.h ɾəhaː hɛː.")
        check("hi", "105", "ˈeːk sˈɔː pˈãc")
    }

    @Test
    fun everySymbolIsOneKokoroKnows() {
        val known = (";:,.!?—…\"()“” \u0303ʣʥʦʨᵝꭧAIOQSTWYᵊabcdefhijklmnopqrstuvwxyzɑɐɒæβɔɕçɖðʤəɚɛɜɟɡɥɨɪʝɯɰŋɳɲɴøɸθœɹɾɻʁɽʂʃʈʧʊʋʌɣɤχʎʒʔˈˌːʰʲ↓→↗↘ᵻ").toSet()
        for ((lang, text) in listOf(
            "es" to "El pingüino Wenceslao hizo kilómetros bajo exhaustiva lluvia; ¡qué frío! (añoraba)",
            "it" to "Quel vituperabile xenofobo zelante assaggia il whisky ed esclama: «alleluja!» Perché? Così.",
            "pt" to "À noite, vovô Kowalsky vê o ímã cair no pé do pinguim queixoso e vovó põe açúcar no chá.",
            "fr" to "Voix ambiguë d'un cœur qui au zéphyr préfère les jattes de kiwis. L'été, 1ᵉʳ août à 10 h.",
            "hi" to "ऋषियों को सताने वाले दुष्ट राक्षसों के राजा रावण का सर्वनाश करने वाले विष्णुवतार भगवान श्रीराम।",
            "ja" to "いろはにほへと、ちりぬるを。ヴァイオリンを弾く「少女」！",
            "zh" to "视野无限广，窗外有蓝天；微风带来了儿童的笑声。",
        )) {
            val sounds = g2p.forLanguage(lang).convert(text)
            assertTrue(sounds.length > 30)
            assertEquals("$lang: $sounds", emptySet<Char>(), sounds.toSet() - known)
        }
    }
}
