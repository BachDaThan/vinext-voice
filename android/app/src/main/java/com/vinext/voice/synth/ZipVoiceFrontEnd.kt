package com.vinext.voice.synth

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The DSP half of ZipVoice, in plain Kotlin: a centred hann STFT, the Kaldi
 * `is_librosa` mel filterbank (100 bins, 0–12 kHz at 24 kHz), log-mel features
 * scaled by 0.1, and the inverse STFT that turns the vocoder's magnitude/phase
 * back into samples.
 *
 * It is separate from [OrtZipVoiceSynthesizer] on purpose: this is pure math
 * (no ONNX Runtime, no Android), so it is covered by JVM unit tests that do not
 * need any weights — the same way [Pcm] and [VoiceDsp] are tested.
 *
 * Constants mirror the reference pipeline (k2-fsa/sherpa-onnx
 * `scripts/zipvoice/zh-en/test_onnx.py`, which is also what
 * `scripts/vizipvoice_engine.py` implements for Kaggle):
 * `n_fft = 1024`, `hop = 256`, `win = 1024`, `hann`, `center = true`,
 * `fmin = 0`, `fmax = 12000`, mel = 2595·log10(1 + f/700), no Slaney norm.
 */
object ZipVoiceFrontEnd {

    const val SAMPLE_RATE = 24_000
    const val N_FFT = 1024
    const val HOP = 256
    const val MEL_BINS = 100
    const val FEAT_SCALE = 0.1f
    const val BINS = N_FFT / 2 + 1

    /** Period `N_FFT` hann window (the reference uses `hann(1024)`, not sym). */
    private val window: FloatArray = FloatArray(N_FFT) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / N_FFT)).toFloat()
    }

    /** (MEL_BINS × BINS) triangular filters, built once. */
    val melBank: Array<FloatArray> by lazy { buildMelBank() }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    private fun buildMelBank(): Array<FloatArray> {
        val nyquist = SAMPLE_RATE / 2.0
        val bins = FloatArray(BINS) { i -> (i * nyquist / (BINS - 1)).toFloat().toDouble() }
        val edges = DoubleArray(MEL_BINS + 2) { i ->
            melToHz(hzToMel(0.0) + (hzToMel(nyquist) - hzToMel(0.0)) * i / (MEL_BINS + 1))
        }
        return Array(MEL_BINS) { m ->
            val lo = edges[m]
            val mid = edges[m + 1]
            val hi = edges[m + 2]
            FloatArray(BINS) { b ->
                val f = bins[b]
                val left = (f - lo) / maxOf(mid - lo, 1e-9)
                val right = (hi - f) / maxOf(hi - mid, 1e-9)
                maxOf(0.0, minOf(left, right)).toFloat()
            }
        }
    }

    /**
     * Magnitude spectrogram of [x] in [frames, BINS] layout, centre-padded the
     * way `center = true` does (reflect when the signal is long enough).
     */
    fun magnitude(x: FloatArray): Array<FloatArray> {
        val pad = N_FFT / 2
        val padded = FloatArray(maxOf(x.size, N_FFT) + 2 * pad)
        if (x.isNotEmpty()) {
            for (i in padded.indices) {
                val src = i - pad
                padded[i] = when {
                    src in x.indices -> x[src]
                    x.size > pad -> x[reflect(src, x.size)]
                    else -> 0f
                }
            }
        }
        val length = maxOf(x.size, N_FFT)
        val frames = 1 + (length + 2 * pad - N_FFT) / HOP
        return Array(frames) { f ->
            val off = f * HOP
            val re = FloatArray(N_FFT)
            val im = FloatArray(N_FFT)
            for (i in 0 until N_FFT) re[i] = padded[off + i] * window[i]
            fft(re, im)
            FloatArray(BINS) { b -> sqrt(re[b] * re[b] + im[b] * im[b]) }
        }
    }

    private fun reflect(i: Int, n: Int): Int {
        var idx = i
        while (idx < 0 || idx >= n) {
            if (idx < 0) idx = -idx
            if (idx >= n) idx = 2 * (n - 1) - idx
        }
        return idx.coerceIn(0, n - 1)
    }

    /** `(frames, 100)` log-mel features already multiplied by [FEAT_SCALE]. */
    fun logMel(wav: FloatArray, bank: Array<FloatArray> = melBank): Array<FloatArray> {
        val mag = magnitude(wav)
        return Array(mag.size) { f ->
            FloatArray(MEL_BINS) { m ->
                var sum = 0f
                val filter = bank[m]
                val frame = mag[f]
                for (b in 0 until BINS) sum += frame[b] * filter[b]
                (ln((sum.toDouble() + 1e-10)) * FEAT_SCALE).toFloat()
            }
        }
    }

    /**
     * Inverse STFT from `[frames, BINS]` complex magnitudes: multiply [mag] by
     * the unit phasor ([cos], [sin]) before calling this, exactly like the
     * reference does. Returns samples already stripped of the centre padding.
     */
    fun istft(real: Array<FloatArray>, imag: Array<FloatArray>): FloatArray {
        val frames = real.size
        if (frames == 0) return FloatArray(0)
        val pad = N_FFT / 2
        val length = HOP * (frames - 1) + N_FFT
        val acc = FloatArray(length)
        val norm = FloatArray(length)
        val re = FloatArray(N_FFT)
        val im = FloatArray(N_FFT)
        for (f in 0 until frames) {
            for (b in 0 until BINS) {
                re[b] = real[f][b]
                im[b] = imag[f][b]
            }
            // Hermitian symmetry for the upper half.
            for (b in BINS until N_FFT) {
                re[b] = real[f][N_FFT - b]
                im[b] = -imag[f][N_FFT - b]
            }
            ifft(re, im)
            val off = f * HOP
            for (i in 0 until N_FFT) {
                acc[off + i] += re[i] * window[i]
                norm[off + i] += window[i] * window[i]
            }
        }
        val out = FloatArray(maxOf(0, length - 2 * pad))
        for (i in out.indices) {
            val n = norm[i + pad]
            out[i] = if (n > 1e-8f) acc[i + pad] / n else 0f
        }
        return out
    }

    /** In-place iterative radix-2 FFT (N_FFT is a power of two). */
    private fun fft(re: FloatArray, im: FloatArray) = transform(re, im, false)
    private fun ifft(re: FloatArray, im: FloatArray) {
        transform(re, im, true)
        for (i in re.indices) {
            re[i] /= re.size
            im[i] /= im.size
        }
    }

    private fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = (if (inverse) 2.0 else -2.0) * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var curR = 1f
                var curI = 0f
                for (k in 0 until len / 2) {
                    val aR = re[i + k]
                    val aI = im[i + k]
                    val bR = re[i + k + len / 2] * curR - im[i + k + len / 2] * curI
                    val bI = re[i + k + len / 2] * curI + im[i + k + len / 2] * curR
                    re[i + k] = aR + bR
                    im[i + k] = aI + bI
                    re[i + k + len / 2] = aR - bR
                    im[i + k + len / 2] = aI - bI
                    val nextR = curR * wr - curI * wi
                    curI = curR * wi + curI * wr
                    curR = nextR
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Drop the model's lead-in silence (same rule as the Python pipeline). */
    fun trimSilence(x: FloatArray, frame: Int = 2048, hop: Int = 512,
                    threshold: Double = 0.5): FloatArray {
        if (x.size <= frame) return x
        var first = 0
        var i = 0
        while (i < x.size - frame) {
            var energy = 0.0
            for (k in 0 until frame) {
                val v = x[i + k].toDouble()
                energy += v * v
            }
            if (energy > threshold) {
                first = i / hop
                break
            }
            i += hop
        }
        val start = maxOf(first - 3, 0) * hop
        return if (start == 0) x else x.copyOfRange(start, x.size)
    }
}
