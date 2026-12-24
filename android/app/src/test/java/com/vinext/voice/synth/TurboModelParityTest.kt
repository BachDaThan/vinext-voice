package com.vinext.voice.synth

import com.vinext.voice.EngineCatalog
import com.vinext.voice.SpeechPlan
import com.vinext.voice.TestIo
import com.vinext.voice.TurboModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** VieNeu Turbo on the real weights against the Python SDK; see [RealModel]. */
class TurboModelParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val real = RealModel()
    private val voices = TurboVoices.parse(TestIo.asset("voices/turbo_voices.bin").readBytes())

    @Test
    fun rendersTheSameAudioAsPython() {
        val tokenizer = TurboTokenizer.fromJson(File(real.dir, "tokenizer.json").readText())
        TurboSynthesizer.load(real.dir, threads = 2).use { model ->
            for (c in real.cases) {
                val text = c.getString("text")
                val phonemes = SpeechPlan.of(text, real.pronunciation).joinToString(" ") { real.vietnamese.convert(it.text) }
                assertEquals(text, c.getString("phonemes"), TurboSynthesizer.markup(phonemes))
                val ids = c.getJSONArray("ids")
                assertEquals(text, (0 until ids.length()).map(ids::getInt), tokenizer.encode(TurboSynthesizer.markup(phonemes)).toList())

                var got = FloatArray(0)
                model.synthesize(
                    phonemes, voices[c.getString("voice")]!!, TurboSynthesizer.Sampling(temperature = 0.0),
                ) { got += it }
                real.compare(c, got, TurboSynthesizer.SAMPLE_RATE)
            }
        }
    }

    @Test
    fun readsAPassage() {
        val engine = real.app(EngineCatalog.TURBO, tmp.root) {
            TurboModel(TurboSynthesizer.load(it, threads = 2), real.vietnamese, voices)
        }
        for (voice in listOf("Hải Đăng", "Mai Anh")) {
            val seconds = real.read(engine, RealModel.PASSAGE, "vieneu-turbo:$voice", "turbo_${voice.replace(' ', '_')}")
            assertTrue("$seconds s", seconds in 8.0..40.0)
        }
        real.read(engine, RealModel.PASSAGE, "vieneu-turbo:Hải Đăng", "turbo_Hải_Đăng_x1.5", rate = 1.5)
        real.read(engine, "Vâng.", "vieneu-turbo:Hải Đăng", "turbo_short")
    }
}
