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

    /**
     * Runs the real networks on exactly the inputs and codes that Python had,
     * after checking that ours are the same but for rounding.
     */
    private inner class Replay(
        private val graphs: TurboGraphs,
        private val codes: List<Int>,
        private val scores: FloatArray,
        private val inputs: FloatArray,
    ) : TurboGraphs by graphs {
        var code = 0
        var input = 0
        var worstScore = 0.0
        var worstInput = 0.0

        private fun recorded(ours: FloatArray): FloatArray {
            val theirs = inputs.copyOfRange(input, input + ours.size)
            input += ours.size
            worstInput = maxOf(worstInput, real.error(theirs, ours))
            return theirs
        }

        override fun prefill(embeddings: FloatArray, rows: Int) = graphs.prefill(recorded(embeddings), rows)
        override fun step(embedding: FloatArray, position: Int) = graphs.step(recorded(embedding), position)
        override fun startFrame(embeddings: FloatArray) = graphs.startFrame(recorded(embeddings))
        override fun continueFrame(embedding: FloatArray, position: Int) =
            graphs.continueFrame(recorded(embedding), position)

        override fun audioLogits(codebook: Int, hidden: FloatArray): FloatArray {
            val got = graphs.audioLogits(codebook, hidden)
            worstScore = maxOf(worstScore, real.error(scores.copyOfRange(code * got.size, (code + 1) * got.size), got))
            return FloatArray(got.size) { if (it == codes[code]) 1e6f else 0f }.also { code++ }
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

                val replay = Replay(
                    graphs, ints(c, "codes"), real.floats(c.getString("logits")), real.floats(c.getString("inputs")),
                )
                var got = FloatArray(0)
                TurboSynthesizer(config, tokenizer, replay)
                    .synthesize(phonemes, voices[c.getString("voice")]!!) { got += it }
                real.report("$text: inputs differ by %.7f, scores by %.7f".format(replay.worstInput, replay.worstScore))
                assertTrue("inputs differ by ${replay.worstInput}", replay.worstInput < 1e-4)
                assertTrue("scores differ by ${replay.worstScore}", replay.worstScore < 1e-3)
                assertEquals("as many codes as Python", ints(c, "codes").size, replay.code)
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
