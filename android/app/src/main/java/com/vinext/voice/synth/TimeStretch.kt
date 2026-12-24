package com.vinext.voice.synth

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Changes the tempo of speech without changing its pitch (WSOLA), while it is
 * still being produced. For engines that cannot be asked for a tempo.
 *
 * Output grows in hops of half a frame. Each hop fades from the natural
 * continuation of the previous one to the piece of input near the wanted
 * position that resembles it most.
 *
 * [tempo] 2.0 makes the speech half as long.
 */
class TimeStretch(private val tempo: Double, sampleRate: Int) {

    private val identity = abs(tempo - 1) < 1e-3
    private val hop = (sampleRate * 0.0225).toInt()
    private val search = (sampleRate * 0.012).toInt()
    private val fadeIn = FloatArray(hop) { (0.5 - 0.5 * cos(PI * (it + 0.5) / hop)).toFloat() }

    /** Input from sample [base] on; older samples are no longer needed. */
    private var input = FloatArray(0)
    private var base = 0
    private var received = 0L
    private var written = 0L
    private var hops = 0

    /** Where the previous hop would continue in the input. */
    private var next = 0

    fun push(samples: FloatArray): FloatArray {
        if (identity || samples.isEmpty()) return samples
        input += samples
        received += samples.size
        return drain(Long.MAX_VALUE)
    }

    /** The rest of the speech. */
    fun finish(): FloatArray {
        if (identity || received == 0L) return FloatArray(0)
        val left = max(0L, (received / tempo).roundToInt() - written)
        input += FloatArray((left * tempo).toInt() + 4 * hop + 2 * search) // silence to read into
        return drain(left)
    }

    private fun drain(limit: Long): FloatArray {
        val out = ArrayList<FloatArray>()
        var size = 0L
        while (size < limit) {
            val target = (hops * hop * tempo).toInt()
            if (max(target + search, next) + hop > base + input.size) break
            val from = if (hops == 0) 0 else bestMatch(target)
            out += FloatArray(hop) {
                val a = fadeIn[it]
                input[next - base + it] * (1 - a) + input[from - base + it] * a
            }
            size += hop
            next = from + hop
            hops++
            val keep = min(next, (hops * hop * tempo).toInt() - search)
            if (keep - base > 8 * hop) {
                input = input.copyOfRange(keep - base, input.size)
                base = keep
            }
        }
        val total = min(size, limit).toInt()
        written += total
        val joined = FloatArray(total)
        out.forEachIndexed { i, piece ->
            piece.copyInto(joined, i * hop, 0, min(hop, total - i * hop))
        }
        return joined
    }

    private fun bestMatch(target: Int): Int {
        val lo = max(base, target - search)
        var best = max(lo, target)
        var bestScore = Double.NEGATIVE_INFINITY
        for (candidate in lo..target + search step STEP) {
            var dot = 0.0
            var energy = 1e-9
            for (i in 0 until hop step STEP) {
                val x = input[candidate - base + i]
                dot += x * input[next - base + i]
                energy += x * x
            }
            val score = dot / sqrt(energy)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best
    }

    private companion object {
        const val STEP = 4
    }
}
