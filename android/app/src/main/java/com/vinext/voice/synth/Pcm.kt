package com.vinext.voice.synth

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Sample-level helpers shared by the synthesizers. */
object Pcm {

    private val SILENCE = 10.0.pow(-45.0 / 20) // -45 dBFS over a 10 ms window
    private const val WINDOW_S = 0.01

    /** Silence kept at each edge by [trimAndFade]. */
    const val EDGE_KEEP_S = 0.04
    private const val FADE_S = 0.015

    /** `vieneu_utils.trim_and_fade`: cut edge silence, then fade to avoid clicks. */
    fun trimAndFade(wav: FloatArray, sampleRate: Int): FloatArray {
        if (wav.isEmpty()) return wav
        val win = maxOf(1, (WINDOW_S * sampleRate).toInt())
        val windows = wav.size / win
        fun loud(w: Int): Boolean {
            var sum = 0.0
            for (i in w * win until (w + 1) * win) sum += abs(wav[i])
            return sum / win > SILENCE
        }
        val first = (0 until windows).firstOrNull(::loud)
        val lead = if (first == null) wav.size else first * win
        val tail = if (first == null) 0 else
            wav.size - ((windows - 1 downTo first).first(::loud) + 1) * win

        val keep = (EDGE_KEEP_S * sampleRate).toInt()
        val out = wav.copyOfRange(maxOf(0, lead - keep), wav.size - maxOf(0, tail - keep))
        val fade = min((FADE_S * sampleRate).toInt(), out.size / 2)
        for (i in 0 until fade) {
            val gain = if (fade == 1) 0f else (0.5 - 0.5 * cos(PI * i / (fade - 1))).toFloat()
            out[i] *= gain
            out[out.size - 1 - i] *= gain
        }
        return out
    }

    /**
     * How many samples to drop from the start of [wav], leaving [EDGE_KEEP_S]
     * of silence; null when all of it is silent.
     */
    fun leadingSilence(wav: FloatArray, sampleRate: Int): Int? {
        val win = maxOf(1, (WINDOW_S * sampleRate).toInt())
        for (at in 0..wav.size - win step win) {
            var sum = 0.0
            for (i in at until at + win) sum += abs(wav[i])
            if (sum / win > SILENCE) return maxOf(0, at - (EDGE_KEEP_S * sampleRate).toInt())
        }
        return null
    }

    /** Seconds of silence at the end of 16-bit [pcm], optionally within [length] bytes. */
    fun trailingSilence(pcm: ByteArray, sampleRate: Int, length: Int = pcm.size): Double {
        require(length >= 0 && length <= pcm.size) { "PCM length is outside its buffer" }
        val win = maxOf(1, (WINDOW_S * sampleRate).toInt())
        var end = length / 2
        while (end >= win) {
            var sum = 0.0
            for (i in end - win until end) {
                sum += abs((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF))
            }
            if (sum / win > SILENCE * 32767) break
            end -= win
        }
        return (length / 2 - end).toDouble() / sampleRate
    }

    /** 16-bit little-endian PCM; what is no number becomes silence. */
    fun toPcm16(wav: FloatArray): ByteArray {
        val out = ByteArray(wav.size * 2)
        toPcm16(wav, out)
        return out
    }

    /** Convert into caller-owned storage, allowing a bounded PCM pool to reuse it. */
    fun toPcm16(wav: FloatArray, out: ByteArray) {
        require(out.size >= wav.size * 2) { "PCM destination is too small" }
        for (i in wav.indices) {
            val s = if (wav[i].isNaN()) 0 else (wav[i].coerceIn(-1f, 1f) * 32767f).roundToInt()
            out[2 * i] = s.toByte()
            out[2 * i + 1] = (s shr 8).toByte()
        }
    }

    /**
     * Samples of a RIFF/WAVE file holding 16-bit PCM (first channel only).
     * Throws when the file is not 16-bit PCM — the clone prompt validator turns
     * that into "not a 16-bit PCM wav" instead of guessing a sample format.
     */
    fun readWav16(bytes: ByteArray): FloatArray {
        require(bytes.size > 44) { "wav too small" }
        require(bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()) { "not RIFF" }
        var pos = 12
        var channels = 1
        var bits = 16
        var dataStart = -1
        var dataLength = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = (bytes[pos + 4].toInt() and 0xFF) or
                ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 7].toInt() and 0xFF) shl 24)
            if (id == "fmt ") {
                channels = (bytes[pos + 10].toInt() and 0xFF) or
                    ((bytes[pos + 11].toInt() and 0xFF) shl 8)
                bits = (bytes[pos + 22].toInt() and 0xFF) or
                    ((bytes[pos + 23].toInt() and 0xFF) shl 8)
            } else if (id == "data") {
                dataStart = pos + 8
                dataLength = minOf(size, bytes.size - dataStart)
                break
            }
            pos += 8 + size + (size and 1)
        }
        require(dataStart >= 0) { "wav has no data chunk" }
        require(bits == 16) { "wav is $bits-bit, need 16" }
        val frames = dataLength / (2 * maxOf(1, channels))
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            val base = dataStart + i * 2 * channels
            val lo = bytes[base].toInt() and 0xFF
            val hi = bytes[base + 1].toInt()
            out[i] = ((hi shl 8) or lo) / 32768f
        }
        return out
    }

    /** The reverse of [toPcm16]. */
    fun fromPcm16(pcm: ByteArray): FloatArray = FloatArray(pcm.size / 2) {
        ((pcm[2 * it + 1].toInt() shl 8) or (pcm[2 * it].toInt() and 0xFF)) / 32767f
    }
}
