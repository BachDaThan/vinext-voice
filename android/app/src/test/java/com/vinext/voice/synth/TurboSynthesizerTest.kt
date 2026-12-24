package com.vinext.voice.synth

import com.vinext.voice.TestIo
import com.vinext.voice.ViNormalizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** The generation loop of VieNeu Turbo with faked networks. */
class TurboSynthesizerTest {

    private val codebooks = 16

    /** Sings code `10 + codebook` in every frame and ends after [frames] of them. */
    private inner class FakeGraphs(private val frames: (utterance: Int) -> Int) : TurboGraphs {
        val decoded = ArrayList<Int>()
        val positions = ArrayList<Int>()
        var prompt = 0
        var utterances = 0
        var resets = 0
        private var frame = 0

        override fun addAudioEmbedding(codebook: Int, code: Int, into: FloatArray, offset: Int) {
            into[offset + 1] += 1f
        }

        override fun audioLogits(codebook: Int, hidden: FloatArray) =
            FloatArray(64) { if (it == 10 + codebook) 50f else 0f }

        override fun prefill(embeddings: FloatArray, rows: Int): FloatArray {
            assertEquals(rows * 2, embeddings.size)
            prompt = rows
            utterances++
            frame = 0
            return FloatArray(2)
        }

        override fun step(embedding: FloatArray, position: Int): FloatArray {
            // All 16 codes of the last frame are fed back.
            assertEquals(16f, embedding[1], 0f)
            positions += position
            frame++
            return FloatArray(2)
        }

        // Hidden value 0 picks the text token: END has the largest embedding.
        override fun startFrame(embeddings: FloatArray) =
            floatArrayOf(if (frame == frames(utterances) - 1) 1f else -1f, 0f, 0f, 0f)

        override fun continueFrame(embedding: FloatArray, position: Int) = FloatArray(2)

        override fun resetCodec() {
            resets++
        }

        override fun decode(codes: IntArray): FloatArray {
            assertEquals((0 until codebooks).map { 10 + it }, codes.take(codebooks))
            decoded += codes.size / codebooks
            // One burst of sound per 5 frames.
            return FloatArray(codes.size / codebooks * 3840) { if (it / 3840 % 5 < 3) 0.5f else 0f }
        }

        override fun close() = Unit
    }

    private fun model(graphs: TurboGraphs): TurboSynthesizer {
        val config = TurboConfig(
            hidden = 2, codebooks = codebooks,
            textEmbedding = FloatArray(20 * 2) { if (it % 2 == 0) (if (it / 2 == END) 9f else it / 200f) else 0f },
            speakerWeight = FloatArray(2 * 4) { it.toFloat() }, speakerBias = FloatArray(2),
            normWeight = floatArrayOf(1f, 0f), normBias = FloatArray(2), normEps = 1e-5f,
            style = 1, promptStart = 2, promptEnd = 3, speechStart = 4, speechEnd = END, refSlot = 6,
        )
        val letters = "abcdefghijklmnopqrstuvwxyz".toList()
        val tokenizer = TurboTokenizer(letters.associate { it.toString() to it - 'a' }.filterValues { it < 20 }, emptyList(), emptyMap())
        return TurboSynthesizer(config, tokenizer, graphs)
    }

    private val voice = TurboVoice("x", FloatArray(4) { 1f }, IntArray(3 * codebooks) { 7 }, codebooks)
    private val long = "ba ba ba ba ba ba ba ba ba ba ba ba"

    @Test
    fun streamsUntilTheModelEnds() {
        val graphs = FakeGraphs { 40 }
        val pieces = ArrayList<Int>()
        assertTrue(model(graphs).synthesize(long, voice) { pieces += it.size })
        assertEquals(listOf(12, 25, 3), graphs.decoded)
        assertEquals(listOf(12, 25, 3).map { it * 3840 }, pieces)
        // Style, start, letters, end, then the 3 frames of the voice.
        assertEquals(2 + long.count { it != ' ' } + 1 + 3, graphs.prompt)
        assertEquals((0 until 39).map { graphs.prompt + it }, graphs.positions)
        assertEquals(1, graphs.resets)
    }

    @Test
    fun neverRunsAway() {
        val graphs = FakeGraphs { Int.MAX_VALUE }
        assertTrue(model(graphs).synthesize(long, voice) {})
        assertEquals(SpeechGuard.maxFrames(long), graphs.decoded.sum())
    }

    @Test
    fun aShortClipWithExtraWordsIsRenderedAgain() {
        val graphs = FakeGraphs { if (it == 1) 13 else 4 } // three bursts, then one
        val pieces = ArrayList<Int>()
        assertTrue(model(graphs).synthesize("ba", voice) { pieces += it.size })
        assertEquals(2, graphs.utterances)
        assertEquals(listOf(4 * 3840), pieces)
    }

    @Test
    fun stopsWithinAFrame() {
        val graphs = FakeGraphs { 40 }
        assertFalse(model(graphs).synthesize(long, voice, cancelled = { graphs.positions.size >= 5 }) {})
        assertEquals(5, graphs.positions.size)
    }

    @Test
    fun samplesOnlyFromTheLikeliestCodes() {
        val logits = floatArrayOf(1f, 5f, 4.9f, -3f, 0f)
        val random = Random(1)
        fun draw(s: TurboSynthesizer.Sampling, recent: RecentCodes = RecentCodes()) =
            (1..300).map { TurboSynthesizer.sample(logits.clone(), s, recent, random) }.toSet()
        assertEquals(setOf(1), draw(TurboSynthesizer.Sampling(temperature = 0.0)))
        assertEquals(setOf(1, 2), draw(TurboSynthesizer.Sampling(topK = 2, topP = 1.0)))
        assertEquals(setOf(1), draw(TurboSynthesizer.Sampling(topP = 0.4)))
        // A code just used is less likely.
        val used = RecentCodes().apply { add(1) }
        assertEquals(setOf(2), draw(TurboSynthesizer.Sampling(temperature = 0.0), used))
    }

    @Test
    fun recentCodesForgetOldOnes() {
        val recent = RecentCodes(window = 3)
        listOf(1, 1, 2, 3).forEach(recent::add)
        val seen = ArrayList<Int>()
        recent.forEach(seen::add)
        assertEquals(listOf(1, 2, 3), seen.sorted())
        recent.add(4)
        seen.clear()
        recent.forEach(seen::add)
        assertEquals(listOf(2, 3, 4), seen.sorted())
    }

    @Test
    fun cuesBecomeEmotionTokens() {
        assertEquals("a <|emotion_1|> b", TurboSynthesizer.markup("a ${ViNormalizer.CUE_LAUGH} b"))
    }

    @Test
    fun tokenizerMergesBytePairsAndKeepsSpecialTokens() {
        val t = TurboTokenizer.fromJson(
            """{"added_tokens":[{"id":9,"content":"<|emotion_1|>"}],
               "model":{"vocab":{"a":1,"b":2,"ab":3,"Ġ":4,"Ġab":5,"É":6,"Ľ":7,"<|unk|>":8},
               "merges":["a b","Ġ ab"]}}""",
        )
        // ɛ is two bytes; `c` is unknown.
        assertArrayEquals(intArrayOf(3, 5, 9, 6, 7, 8), t.encode("ab ab<|emotion_1|>ɛc"))
    }

    @Test
    fun allPresetVoicesArePacked() {
        val voices = TurboVoices.parse(TestIo.asset("voices/turbo_voices.bin").readBytes())
        assertEquals(25, voices.names.size)
        for (name in voices.names) {
            val v = voices[name]!!
            assertEquals(name, codebooks, v.codebooks)
            assertTrue(name, v.frames in 5..200 && v.codes.all { it in 0..1023 })
        }
    }

    private companion object {
        const val END = 5
    }
}
