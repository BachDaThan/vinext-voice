package com.vinext.voice.synth

import com.vinext.voice.NativeVoiceCore
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Stateful voice colour for streaming playback.
 *
 * [VoiceDsp.colour] colours a whole chunk offline (parity-tested against
 * Python). That forces coloured voices (reverb/radio/bright packs, system
 * voices) to wait for the entire chunk before the first sample plays. This
 * processor carries shelf/reverb/radio state across ~100 ms blocks, so the
 * engine can colour each decoded piece as it arrives.
 *
 * Block invariance: the shelf, Schroeder combs/all-passes and the radio
 * bandpass are causal LTI filters carried in Double state (the offline
 * path's precision), so streaming shelf/reverb output is bit-identical to
 * [VoiceDsp.colour] (SpeechFxTest's byte-exact contract still holds) —
 * EXCEPT radio, whose offline path normalizes by the whole-chunk peak
 * (non-causal). Streaming radio uses tanh drive plus a
 * fixed 0.89 ceiling instead (tanh output is bounded by construction), so
 * quiet radio speech can be a little quieter than offline; it can never
 * clip. The offline [VoiceDsp.colour] is untouched and remains the parity
 * reference (SynthVectorsTest).
 *
 * When the native SDK is present (and no high-shelf brightness is asked —
 * the C tone stage is a lowpass, not an RBJ shelf), the C streaming FX is
 * used instead; it is block-invariant by construction (host-verified,
 * scripts/host_test_voice_sdk.sh).
 */
interface StreamingFxProcessor : AutoCloseable {
    /** Colour [samples] in place; returns the same array for convenience. */
    fun process(samples: FloatArray): FloatArray

    /** Emit any tail (native reverb drain); default: nothing left over. */
    fun flush(emit: (FloatArray) -> Unit) = Unit

    /** Release native slots; the Kotlin processor holds no native state. */
    override fun close() = Unit
}

/** One biquad with carried DF1 state (same recurrence as [Biquad.run]). */
internal class StreamingBiquad(private val b: Biquad) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun processInPlace(x: DoubleArray, count: Int = x.size) {
        for (i in 0 until count) {
            val input = if (x[i].isFinite()) x[i] else 0.0
            val y = b.b0 * input + z1
            z1 = b.b1 * input - b.a1 * y + z2
            z2 = b.b2 * input - b.a2 * y
            x[i] = y
        }
    }
}

/**
 * Schroeder reverb with carried delay lines — the streaming twin of the
 * offline `reverb()` in VoiceDsp.kt (four feedback combs, two all-passes).
 * Each stage keeps an input-history ring and (for all-passes) an
 * output-history ring, so block boundaries are invisible.
 */
internal class StreamingReverb(sampleRate: Int, private val mix: Double) {
    private class Line(val delay: Int) {
        val ring = DoubleArray(delay)
        var head = 0
        fun read(): Double = ring[head]
        fun write(v: Double) {
            ring[head] = v
            head = if (head + 1 == delay) 0 else head + 1
        }
    }

    private class Comb(delay: Int, val gain: Double) {
        val history = Line(delay)
    }

    private class AllPass(delay: Int) {
        val inputHistory = Line(delay)
        val outputHistory = Line(delay)
    }

    private val combs: List<Comb>
    private val passes: List<AllPass>
    private var dry = DoubleArray(0)
    private var wet = DoubleArray(0)

    init {
        fun delay(ms: Double) = max(1, (sampleRate * ms / 1000).toInt())
        combs = doubleArrayOf(29.7, 37.1, 41.1, 43.7).map { ms ->
            val d = delay(ms)
            Comb(d, 10.0.pow(-3.0 * (d.toDouble() / sampleRate) / DECAY_S))
        }
        passes = doubleArrayOf(5.0, 1.7).map { AllPass(delay(it)) }
    }

    fun processInPlace(x: DoubleArray, count: Int = x.size) {
        if (dry.size < count) dry = DoubleArray(count)
        if (wet.size < count) wet = DoubleArray(count)
        x.copyInto(dry, 0, 0, count)
        wet.fill(0.0, 0, count)
        for (comb in combs) {
            for (i in 0 until count) {
                val y = finite(x[i] + comb.gain * comb.history.read())
                comb.history.write(y)
                wet[i] += y / 4
            }
        }
        for (pass in passes) {
            for (i in 0 until count) {
                val win = wet[i]
                val y = finite(-ALLPASS_GAIN * win + pass.inputHistory.read() +
                    ALLPASS_GAIN * pass.outputHistory.read())
                pass.inputHistory.write(win)
                pass.outputHistory.write(y)
                wet[i] = y
            }
        }
        for (i in 0 until count) {
            x[i] = finite((1 - mix) * dry[i] + mix * wet[i])
        }
    }

    private fun finite(v: Double): Double = if (v.isFinite()) v else 0.0

    private companion object {
        const val DECAY_S = 1.1
        const val ALLPASS_GAIN = 0.7
    }
}

/** The Kotlin streaming processor: shelf -> reverb -> radio, state carried. */
internal class KotlinStreamingFx(dsp: VoiceDsp, sampleRate: Int) : StreamingFxProcessor {

    private val shelf: StreamingBiquad? =
        if (abs(dsp.brightnessDb) >= 0.05) StreamingBiquad(highShelf(sampleRate, 3000.0, dsp.brightnessDb)) else null
    private val reverb: StreamingReverb? =
        if (dsp.reverbMix > 0) StreamingReverb(sampleRate, dsp.reverbMix) else null
    private val radioSections: List<StreamingBiquad> =
        if (dsp.radio) butterworthBandpass(4, 300.0, 3400.0, sampleRate).map(::StreamingBiquad) else emptyList()

    private var work = DoubleArray(0)

    override fun process(samples: FloatArray): FloatArray {
        // Double scratch: stage boundaries stay at offline precision, and
        // the Float<->Double conversions are pointwise, so block boundaries
        // cannot change a single output sample (shelf/reverb bit-exact).
        if (work.size < samples.size) work = DoubleArray(samples.size)
        for (i in samples.indices) {
            val v = samples[i]
            work[i] = if (v.isFinite()) v.toDouble() else 0.0
        }
        // Stages only process this piece's samples: `work` may be larger
        // (kept from a longer earlier piece) and its stale tail must not
        // advance the filter state. No per-sample clamp here — the engine
        // applies the offline peak gain to the finished chunk instead.
        shelf?.processInPlace(work, samples.size)
        reverb?.processInPlace(work, samples.size)
        if (radioSections.isNotEmpty()) {
            for (section in radioSections) section.processInPlace(work, samples.size)
            for (i in samples.indices) {
                work[i] = tanh(work[i] * DRIVE) / DRIVE_NORM * RADIO_CEILING
            }
        }
        for (i in samples.indices) samples[i] = work[i].toFloat()
        return samples
    }

    private companion object {
        const val DRIVE = 1.8
        val DRIVE_NORM = tanh(DRIVE)
        const val RADIO_CEILING = 0.89
    }
}

/** Bridges the C streaming FX (PCM16 blocks) to the FloatArray engine path. */
internal class NativeStreamingFx(
    private val session: NativeVoiceCore.NativeFxSession,
) : StreamingFxProcessor {

    override fun process(samples: FloatArray): FloatArray {
        if (samples.isEmpty()) return samples
        val pcm = Pcm.toPcm16(samples)
        val coloured = session.process(pcm) ?: return samples
        if (coloured.isEmpty()) return FloatArray(0)
        // The native stage may return a different length (drained tail);
        // the engine must use this returned array, not the input buffer.
        return Pcm.fromPcm16(coloured)
    }

    override fun flush(emit: (FloatArray) -> Unit) {
        val tail = session.flush()
        if (tail.isNotEmpty()) emit(Pcm.fromPcm16(tail))
    }

    override fun close() = session.close()
}

/** Builds the streaming processor for one chunk render. */
object StreamingVoiceFx {

    /**
     * Native when present and the colour is reverb/radio only (the C tone
     * stage is a lowpass and cannot do brightness shelf boost); Kotlin
     * otherwise. Returns null for an identity DSP (engine streams plain).
     */
    fun create(dsp: VoiceDsp, sampleRate: Int): StreamingFxProcessor? {
        if (!dsp.colours) return null
        val needsShelf = abs(dsp.brightnessDb) >= 0.05
        if (!needsShelf && NativeVoiceCore.available) {
            val session = NativeVoiceCore.fxSession(
                sampleRate = sampleRate,
                reverbMix = dsp.reverbMix.toFloat(),
                radio = dsp.radio,
            )
            if (session != null) return NativeStreamingFx(session)
        }
        return KotlinStreamingFx(dsp, sampleRate)
    }
}
