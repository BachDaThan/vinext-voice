package com.vinext.voice.synth

import com.vinext.voice.EngineCatalog
import com.vinext.voice.KokoroModel
import com.vinext.voice.TestIo
import com.vinext.voice.g2p.IntlG2p
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Kokoro on the real weights against ONNX Runtime in Python; see [RealModel]. */
class KokoroModelParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val real = RealModel()

    @Test
    fun rendersTheSameAudioAsPython() {
        KokoroSynthesizer.load(real.dir, threads = 2).use { model ->
            for (c in real.cases) {
                val got = model.synthesize(
                    c.getString("phonemes"), c.getString("voice"), c.getDouble("speed"), trim = false,
                )
                real.compare(c, got, KokoroSynthesizer.SAMPLE_RATE)
            }
        }
    }

    @Test
    fun readsEveryLanguage() {
        val g2p = IntlG2p { TestIo.asset(it).readBytes() }
        val engine = real.app(EngineCatalog.KOKORO, tmp.root) {
            KokoroModel(KokoroSynthesizer.load(it, threads = 2), g2p::forLanguage)
        }
        for ((voice, text) in PASSAGES) {
            val seconds = real.read(engine, text, "kokoro:$voice", "kokoro_$voice")
            assertTrue("$voice: $seconds s", seconds in 4.0..30.0)
        }
    }

    private companion object {
        val PASSAGES = mapOf(
            "af_heart" to "Chapter 12: the old man walked slowly toward the river. \"Who are you?\" she asked. It was 1995, and nobody answered.",
            "bm_george" to "The meeting starts at 10:30 on March 21st. We used to live near the theatre, but now we live in London.",
            "jf_alpha" to "今日は東京へ行きました。桜の花が満開で、とてもきれいだった。3人の友達と、2時間ぐらい散歩しました。",
            "zf_xiaobei" to "今天天气很好，我们去公园散步吧。他每天早上7点起床，然后去跑步。这本书非常有意思。",
            "ef_dora" to "Hola, ¿cómo estás hoy? La guerra terminó ayer y el niño quiere jugar con su perro en la ciudad.",
            "ff_siwis" to "Bonjour, comment allez-vous ? Les enfants jouent dans le jardin, et nous allons à la plage demain matin.",
            "hf_alpha" to "नमस्ते, आप कैसे हैं? आज मौसम बहुत अच्छा है। लड़का किताब पढ़ रहा है। हम कल दिल्ली जाएँगे।",
            "if_sara" to "Ciao, come stai oggi? La città è bellissima e gli amici sono arrivati. Vorrei un bicchiere d'acqua, per favore.",
            "pf_dora" to "Olá, tudo bem com você? O tempo está bonito hoje. Eu gostaria de um copo de água, por favor.",
        )
    }
}
