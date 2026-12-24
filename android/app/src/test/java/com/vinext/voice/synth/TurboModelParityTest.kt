package com.vinext.voice.synth

import com.vinext.voice.EngineCatalog
import com.vinext.voice.SpeechPlan
import com.vinext.voice.TestIo
import com.vinext.voice.TurboModel
import org.json.JSONObject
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

    /** Runs the real networks, but goes on with the codes that Python sampled. */
    private inner class Replay(
        private val graphs: TurboGraphs, private val codes: List<Int>, private val scores: FloatArray,
    ) : TurboGraphs by graphs {
        var at = 0
        var agreed = 0
        var worst = 0.0

        override fun audioLogits(codebook: Int, hidden: FloatArray): FloatArray {
            val got = graphs.audioLogits(codebook, hidden)
            val want = scores.copyOfRange(at * got.size, (at + 1) * got.size)
            worst = maxOf(worst, real.error(want, got))
            fun best(x: FloatArray) = x.indices.maxByOrNull { x[it] }
            if (best(got) == best(want)) agreed++
            return FloatArray(got.size) { if (it == codes[at]) 1e6f else 0f }.also { at++ }
        }
    }

    @Test
    fun rendersTheSameAudioAsPython() {
        val config = TurboConfig.load(real.dir)
        val tokenizer = TurboTokenizer.fromJson(File(real.dir, "tokenizer.json").readText())
        OrtTurboGraphs(real.dir, threads = 2).use { graphs ->
            for (c in real.cases) {
                val text = c.getString("text")
                val phonemes = SpeechPlan.of(text, real.pronunciation).joinToString(" ") { real.vietnamese.convert(it.text) }
                assertEquals(text, c.getString("phonemes"), TurboSynthesizer.markup(phonemes))
                assertEquals(text, ints(c, "ids"), tokenizer.encode(TurboSynthesizer.markup(phonemes)).toList())

                val replay = Replay(graphs, ints(c, "codes"), real.floats(c.getString("logits")))
                var got = FloatArray(0)
                TurboSynthesizer(config, tokenizer, replay)
                    .synthesize(phonemes, voices[c.getString("voice")]!!) { got += it }
                real.report("$text: worst score error %.5f, ${replay.agreed} of ${replay.at} codes agree".format(replay.worst))
                assertEquals("as many codes as Python", ints(c, "codes").size, replay.at)
                real.compare(c, got, TurboSynthesizer.SAMPLE_RATE)
            }
        }
    }

    private fun ints(case: JSONObject, name: String) = case.getJSONArray(name).let { a -> (0 until a.length()).map(a::getInt) }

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
