package com.vinext.voice.synth

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * The timbre half of a voice-pack seed: brightness, reverb and radio, with the
 * same filters as scripts/voice_fx.py (VoiceDspVectorsTest).
 *
 * Pitch and speed are not here. Python has to shift finished audio with WSOLA;
 * on the device [SpeechEngine][com.vinext.voice.SpeechEngine] plays the samples
 * faster or slower and asks the model for the right duration instead, which
 * costs nothing; only ViZipVoice needs [TimeStretch] for that.
 */
data class VoiceDsp(
    val pitchSemitones: Double = 0.0,
    val speed: Double = 1.0,
    val brightnessDb: Double = 0.0,
    val reverbMix: Double = 0.0,
    val radio: Boolean = false,
) {
    /** Whether [colour] does anything. */
    val colours: Boolean get() = brightnessDb != 0.0 || reverbMix != 0.0 || radio

    /** Colour [wav] in place of a new voice; an identity seed returns it as is. */
    fun colour(wav: FloatArray, sampleRate: Int): FloatArray {
        if (!colours) return wav
        // One NaN sample would spread through the filters over all that follows.
        var y = DoubleArray(wav.size) { if (wav[it].isFinite()) wav[it].toDouble() else 0.0 }
        if (abs(brightnessDb) >= 0.05) y = highShelf(sampleRate, 3000.0, brightnessDb).run(y)
        if (reverbMix > 0) y = reverb(y, sampleRate, reverbMix)
        if (radio) y = radio(y, sampleRate)
        val peak = y.maxOfOrNull { abs(it) } ?: 0.0
        val gain = if (!radio && peak >= 0.999) 0.891 / peak else 1.0
        return FloatArray(y.size) { (y[it] * gain).toFloat() }
    }

    companion object {
        const val MAX_BRIGHTNESS_DB = 6.0

        /** Parse and clamp to SAFE_DSP_LIMITS, like `voice_fx.clamp_seed`. */
        fun fromSeed(o: JSONObject): VoiceDsp {
            fun value(key: String, normal: Double, min: Double, max: Double): Double =
                o.optDouble(key, normal).let { if (it.isNaN()) normal else it.coerceIn(min, max) }
            return VoiceDsp(
                pitchSemitones = value("pitch_st", 0.0, -6.0, 6.0),
                speed = value("speed", 1.0, 0.80, 1.25),
                brightnessDb = value("brightness_db", 0.0, -MAX_BRIGHTNESS_DB, MAX_BRIGHTNESS_DB),
                reverbMix = value("reverb_mix", 0.0, 0.0, 0.45),
                radio = o.optBoolean("radio", false),
            )
        }
    }
}

internal class Biquad(
    val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double,
) {
    fun run(x: DoubleArray): DoubleArray {
        var z1 = 0.0
        var z2 = 0.0
        return DoubleArray(x.size) {
            val y = b0 * x[it] + z1
            z1 = b1 * x[it] - a1 * y + z2
            z2 = b2 * x[it] - a2 * y
            y
        }
    }
}

/** RBJ audio-EQ-cookbook high shelf, S = 1. */
internal fun highShelf(sr: Int, freq: Double, gainDb: Double): Biquad {
    val a = 10.0.pow(gainDb / 40)
    val w = 2 * PI * freq / sr
    val c = cos(w)
    val q = 2 * sqrt(a) * (sin(w) / 2 * sqrt(2.0))
    val a0 = (a + 1) - (a - 1) * c + q
    return Biquad(
        b0 = a * ((a + 1) + (a - 1) * c + q) / a0,
        b1 = -2 * a * ((a - 1) + (a + 1) * c) / a0,
        b2 = a * ((a + 1) + (a - 1) * c - q) / a0,
        a1 = 2 * ((a - 1) - (a + 1) * c) / a0,
        a2 = ((a + 1) - (a - 1) * c - q) / a0,
    )
}

/** Schroeder reverb: four parallel combs into two all-passes. */
private fun reverb(x: DoubleArray, sr: Int, mix: Double, decayS: Double = 1.1): DoubleArray {
    fun delay(ms: Double) = max(1, (sr * ms / 1000).toInt())
    var wet = DoubleArray(x.size)
    for (ms in doubleArrayOf(29.7, 37.1, 41.1, 43.7)) {
        val d = delay(ms)
        val g = 10.0.pow(-3.0 * (d.toDouble() / sr) / decayS)
        val y = DoubleArray(x.size)
        for (i in x.indices) {
            y[i] = x[i] + if (i >= d) g * y[i - d] else 0.0
            wet[i] += y[i] / 4
        }
    }
    for (ms in doubleArrayOf(5.0, 1.7)) {
        val d = delay(ms)
        val g = 0.7
        val y = DoubleArray(x.size)
        for (i in x.indices) {
            y[i] = -g * wet[i] + if (i >= d) wet[i - d] + g * y[i - d] else 0.0
        }
        wet = y
    }
    return DoubleArray(x.size) { (1 - mix) * x[it] + mix * wet[it] }
}

/** Telephone band (300-3400 Hz) with soft saturation, normalized to 0.89. */
private fun radio(x: DoubleArray, sr: Int): DoubleArray {
    var y = x
    for (section in butterworthBandpass(4, 300.0, 3400.0, sr)) y = section.run(y)
    y = DoubleArray(y.size) { tanh(y[it] * 1.8) / tanh(1.8) }
    val peak = y.maxOfOrNull { abs(it) }?.takeIf { it > 0 } ?: 1.0
    return DoubleArray(y.size) { y[it] / peak * 0.89 }
}

private class Complex(val re: Double, val im: Double) {
    operator fun plus(o: Complex) = Complex(re + o.re, im + o.im)
    operator fun minus(o: Complex) = Complex(re - o.re, im - o.im)
    operator fun times(o: Complex) = Complex(re * o.re - im * o.im, re * o.im + im * o.re)
    operator fun times(k: Double) = Complex(re * k, im * k)
    operator fun div(o: Complex): Complex {
        val d = o.re * o.re + o.im * o.im
        return Complex((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d)
    }
    fun abs() = kotlin.math.hypot(re, im)
    fun sqrt(): Complex {
        val r = abs()
        val s = kotlin.math.sqrt((r + re) / 2)
        val t = kotlin.math.sqrt((r - re) / 2)
        return Complex(s, if (im < 0) -t else t)
    }
}

/** `scipy.signal.butter(order, [lo, hi], "bandpass", output="sos")` for even orders. */
internal fun butterworthBandpass(order: Int, lo: Double, hi: Double, sr: Int): List<Biquad> {
    val fs2 = 2.0 * sr
    val wLo = fs2 * tan(PI * lo / sr)
    val wHi = fs2 * tan(PI * hi / sr)
    val bandwidth = wHi - wLo
    val w0sq = Complex(wLo * wHi, 0.0)
    val centre = Complex(cos(2 * atan(sqrt(wLo * wHi) / fs2)), sin(2 * atan(sqrt(wLo * wHi) / fs2)))
    val one = Complex(1.0, 0.0)

    val sections = ArrayList<Biquad>()
    for (k in 0 until order / 2) {
        val theta = PI * (2 * k + 1) / (2 * order) + PI / 2
        val p = Complex(cos(theta), sin(theta)) * (bandwidth / 2)
        val root = (p * p - w0sq).sqrt()
        for (s in listOf(p + root, p - root)) {
            val z = (Complex(fs2, 0.0) + s) / (Complex(fs2, 0.0) - s)
            val a1 = -2 * z.re
            val a2 = z.re * z.re + z.im * z.im
            // Zeros at z = +1 and -1; unity gain at the band centre.
            val zi = one / centre
            val num = one - zi * zi
            val den = one + zi * a1 + zi * zi * a2
            val g = den.abs() / num.abs()
            sections += Biquad(g, 0.0, -g, a1, a2)
        }
    }
    return sections
}
