package com.vinext.voice.synth

import com.vinext.voice.BatteryPolicy.Tier
import com.vinext.voice.EngineCatalog
import com.vinext.voice.NanoModel
import com.vinext.voice.SpeechPlan
import com.vinext.voice.TestIo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** VieNeu Nano on the real weights against the Python SDK; see [RealModel]. */
class NanoModelParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val real = RealModel()
    private val voices = NanoVoices.parse(TestIo.asset("voices/nano_voices.bin").readBytes())

    @Test
    fun rendersTheSameAudioAsPython() {
        val noise = real.floats("noise.f32")
        NanoSynthesizer.load(real.dir, threads = 2).use { model ->
            for (c in real.cases) {
                val text = c.getString("text")
                val phonemes = SpeechPlan.of(text, real.pronunciation).joinToString(" ") { real.vietnamese.convert(it.text) }
                assertEquals(text, c.getString("phonemes"), phonemes)

                val quality = NanoSynthesizer.Quality.entries.first { it.steps == c.optInt("steps", 16) }
                val got = model.synthesize(
                    phonemes, voices[c.getString("voice")]!!, quality = quality,
                    noise = { x -> noise.copyInto(x, 0, 0, x.size) },
                )!!
                real.compare(c, got, NanoSynthesizer.SAMPLE_RATE)
            }
        }
    }

    @Test
    fun readsAPassage() {
        val engine = real.app(EngineCatalog.NANO, tmp.root) {
            NanoModel(NanoSynthesizer.load(it, threads = 2), real.vietnamese, voices)
        }
        for ((voice, tier) in listOf("Minh Quân" to Tier.TURBO, "Mai Anh" to Tier.NANO)) {
            val seconds = real.read(engine, RealModel.PASSAGE, "vieneu-nano:$voice", "nano_${voice.replace(' ', '_')}", tier)
            assertTrue("$seconds s", seconds in 8.0..40.0)
        }
    }
}
