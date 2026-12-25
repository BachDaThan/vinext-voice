package com.vinext.voice.synth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

/**
 * Streaming Voice FX (Hạng mục 1.2): stateful per-piece processing used by
 * the engine so coloured voices play immediately instead of waiting for a
 * whole chunk.
 *
 * Contract under test: for shelf/reverb the streamed output is
 * **bit-identical** to offline [VoiceDsp.colour] and independent of block
 * boundaries (Double state, pointwise Float↔Double at stage edges).
 * Radio additionally applies a causal tanh drive with a fixed ceiling in
 * place of the offline whole-chunk peak normalisation — outputs differ by
 * a bounded gain, never by time-varying artefacts at block edges.
 */
class StreamingVoiceFxTest {

    private val sampleRate = 24_000

    private fun sine(frames: Int, hz: Double = 1000.0, amp: Double = 0.2): FloatArray =
        FloatArray(frames) { i -> (amp * sin(2.0 * Math.PI * hz * i / sampleRate)).toFloat() }

    private fun streamed(dsp: VoiceDsp, input: FloatArray, block: Int): FloatArray {
        val fx = StreamingVoiceFx.create(dsp, sampleRate)!!
        val out = ArrayList<FloatArray>()
        var at = 0
        while (at < input.size) {
            val end = minOf(at + block, input.size)
            out += fx.process(input.copyOfRange(at, end))
            at = end
        }
        fx.flush { out += it }
        fx.close()
        val result = FloatArray(out.sumOf { it.size })
        var pos = 0
        for (part in out) {
            part.copyInto(result, pos)
            pos += part.size
        }
        return result
    }

    @Test
    fun identityDspNeedsNoProcessor() {
        assertNull(StreamingVoiceFx.create(VoiceDsp(), sampleRate))
    }

    @Test
    fun shelfAndReverbAreBitIdenticalToOfflineColour() {
        val dsp = VoiceDsp(brightnessDb = 6.0, reverbMix = 0.35)
        val input = sine(48_000)
        val offline = dsp.colour(input.copyOf(), sampleRate)
        val whole = streamed(dsp, input, input.size)
        assertArrayEquals(offline, whole, 0.0f)
    }

    @Test
    fun blockBoundariesDoNotChangeOutput() {
        val dsp = VoiceDsp(brightnessDb = -4.0, reverbMix = 0.5)
        val input = sine(50_000, hz = 700.0)
        val whole = streamed(dsp, input, input.size)
        for (block in listOf(1, 17, 240, 2400, 8192)) {
            assertArrayEquals("block=$block", whole, streamed(dsp, input, block), 0.0f)
        }
    }

    @Test
    fun reverbOnlyAndShelfOnlyAreBlockInvariant() {
        val input = sine(24_000, hz = 500.0)
        val reverbOnly = VoiceDsp(reverbMix = 0.8)
        assertArrayEquals(
            streamed(reverbOnly, input, input.size),
            streamed(reverbOnly, input, 333), 0.0f,
        )
        val shelfOnly = VoiceDsp(brightnessDb = 3.0)
        assertArrayEquals(
            streamed(shelfOnly, input, input.size),
            streamed(shelfOnly, input, 1024), 0.0f,
        )
    }

    @Test
    fun radioIsBlockInvariantAndBoundedVersusOffline() {
        val dsp = VoiceDsp(radio = true)
        val input = sine(48_000, hz = 1000.0, amp = 0.5)
        val whole = streamed(dsp, input, input.size)
        assertArrayEquals(whole, streamed(dsp, input, 2400), 0.0f)
        // Versus offline colour (peak-normalised): same waveform through the
        // same bandpass, differing only by the documented fixed ceiling.
        val offline = dsp.colour(input.copyOf(), sampleRate)
        var maxDiff = 0f
        for (i in whole.indices) {
            assertTrue(whole[i].isFinite())
            maxDiff = maxOf(maxDiff, abs(whole[i] - offline[i]))
        }
        assertTrue("maxDiff=$maxDiff", maxDiff < 0.35f)
        assertTrue(whole.maxOf { abs(it) } <= 0.891f + 1e-6f)
    }

    @Test
    fun nanAndInfiniteSamplesBecomeSilenceNotPoison() {
        val dsp = VoiceDsp(brightnessDb = 6.0, reverbMix = 0.35, radio = true)
        val input = sine(4_800)
        input[10] = Float.NaN
        input[11] = Float.POSITIVE_INFINITY
        input[12] = Float.NEGATIVE_INFINITY
        val out = streamed(dsp, input, 2400)
        assertTrue(out.all { it.isFinite() })
        assertTrue(abs(out.maxOf { abs(it) }) <= 0.891f + 1e-6f)
    }

    @Test
    fun emptyBlocksAreHarmless() {
        val fx = KotlinStreamingFx(VoiceDsp(reverbMix = 0.3), sampleRate)
        assertEquals(0, fx.process(FloatArray(0)).size)
        fx.flush { throw AssertionError("Kotlin streaming fx must not emit on flush") }
        fx.close()
    }
}
