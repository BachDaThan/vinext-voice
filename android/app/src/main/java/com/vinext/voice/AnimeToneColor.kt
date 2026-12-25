package com.vinext.voice

import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Anime tone-color reference clips: a 3–8 s WAV of the character voice.
 *
 * The clip is decoded (PCM16 WAV, mono or stereo-downmixed) and resampled
 * linearly to the engine sample rate, then handed to the native STFT
 * spectral-envelope transfer ([NativeVoiceCore.toneColorTransfer]). WAV is
 * the accepted format on purpose: decoding mp3/m4a would need MediaCodec
 * plumbing that cannot be verified off-device; the picker copies the chosen
 * file and a non-WAV pick fails loudly in the UI instead of silently
 * erasing the effect. Duration is clamped to 3–8 s of audio (the envelope
 * statistics are stable there; longer clips only cost RAM).
 */
object AnimeToneColor {

    const val MIN_SECONDS = 3.0
    const val MAX_SECONDS = 8.0
    private const val MAX_BYTES = 8 * 1024 * 1024

    /** Decoded mono PCM16 at [sampleRate]; throws IOException on bad clips. */
    class RefClip(val pcm16: ByteArray, val sampleRate: Int) {
        val seconds: Double get() = sampleRate.takeIf { it > 0 }?.let { pcm16.size / 2.0 / it } ?: 0.0
    }

    /** Load [file], resampled to [targetRate]. Fail-closed: throws on misuse. */
    fun loadWav(file: File, targetRate: Int): RefClip {
        require(targetRate in 8_000..96_000) { "targetRate out of range" }
        if (!file.isFile) throw IOException("clip mẫu không tồn tại")
        if (file.length() > MAX_BYTES) throw IOException("clip mẫu quá lớn (>8 MB)")
        val bytes = file.readBytes()
        val (pcm, rate) = decodePcm16Wav(bytes)
        val resampled = if (rate == targetRate) pcm else resampleLinear(pcm, rate, targetRate)
        val seconds = resampled.size / 2.0 / targetRate
        if (seconds < MIN_SECONDS) {
            throw IOException("clip mẫu ngắn hơn 3 giây (${"%.1f".format(seconds)}s)")
        }
        val maxSamples = (MAX_SECONDS * targetRate).toInt() * 2
        return RefClip(
            if (resampled.size > maxSamples) resampled.copyOf(maxSamples) else resampled,
            targetRate,
        )
    }

    /** RIFF/WAVE PCM16 decoder. Returns (mono PCM16 LE bytes, sampleRate). */
    internal fun decodePcm16Wav(bytes: ByteArray): Pair<ByteArray, Int> {
        fun tag(at: Int) = bytes.decodeToString(at, at + 4, Charsets.US_ASCII)
        fun u16(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
        fun u32(at: Int) = (bytes[at].toLong() and 0xFF) or
            ((bytes[at + 1].toLong() and 0xFF) shl 8) or
            ((bytes[at + 2].toLong() and 0xFF) shl 16) or
            ((bytes[at + 3].toLong() and 0xFF) shl 24)

        if (bytes.size < 44 || tag(0) != "RIFF" || tag(8) != "WAVE") {
            throw IOException("không phải file WAV")
        }
        var format = 0
        var channels = 0
        var rate = 0
        var bits = 0
        var dataAt = -1
        var dataLen = 0
        var at = 12
        while (at + 8 <= bytes.size) {
            val id = tag(at)
            val size = u32(at + 4).toInt()
            val body = at + 8
            if (body > bytes.size) throw IOException("WAV hỏng: chunk vượt quá file")
            when (id) {
                "fmt " -> {
                    if (size < 16 || body + 16 > bytes.size) throw IOException("WAV hỏng: khối fmt")
                    format = u16(body)
                    channels = u16(body + 2)
                    rate = u32(body + 4).toInt()
                    bits = u16(body + 14)
                }
                "data" -> {
                    dataAt = body
                    dataLen = minOf(size, bytes.size - body)
                }
            }
            at = body + size + (size and 1) // chunks are word-aligned
        }
        if (format != 1) throw IOException("chỉ hỗ trợ WAV PCM (định dạng $format)")
        if (bits != 16) throw IOException("chỉ hỗ trợ WAV 16-bit (được ${bits}-bit)")
        if (channels !in 1..2) throw IOException("chỉ hỗ trợ WAV mono/stereo")
        if (rate !in 4_000..192_000) throw IOException("tần số mẫu lạ: $rate")
        if (dataAt < 0 || dataLen < 2) throw IOException("WAV không có dữ liệu")

        val frameBytes = channels * 2
        val usable = dataLen / frameBytes * frameBytes
        if (channels == 1) {
            return bytes.copyOfRange(dataAt, dataAt + usable) to rate
        }
        // Stereo -> mono downmix into a fresh buffer (one-time load cost).
        val mono = ByteArray(usable / 2)
        var i = 0
        while (i < usable) {
            val l = (bytes[dataAt + i].toInt() and 0xFF) or (bytes[dataAt + i + 1].toInt() shl 8)
            val r = (bytes[dataAt + i + 2].toInt() and 0xFF) or (bytes[dataAt + i + 3].toInt() shl 8)
            val m = ((l + r) / 2).coerceIn(-32768, 32767)
            mono[i / 2] = m.toByte()
            mono[i / 2 + 1] = (m shr 8).toByte()
            i += frameBytes
        }
        return mono to rate
    }

    /** Linear-interpolation resample of mono PCM16 LE bytes. */
    internal fun resampleLinear(pcm16: ByteArray, fromRate: Int, toRate: Int): ByteArray {
        val inFrames = pcm16.size / 2
        if (inFrames == 0 || fromRate == toRate) return pcm16
        val outFrames = (inFrames.toLong() * toRate / fromRate).toInt().coerceAtLeast(1)
        val out = ByteArray(outFrames * 2)
        fun sample(at: Int): Int =
            (pcm16[at * 2].toInt() and 0xFF) or (pcm16[at * 2 + 1].toInt() shl 8)
        for (o in 0 until outFrames) {
            val pos = o.toDouble() * fromRate / toRate
            val i0 = pos.toInt().coerceIn(0, inFrames - 1)
            val i1 = minOf(i0 + 1, inFrames - 1)
            val frac = (pos - i0).coerceIn(0.0, 1.0)
            val v = (sample(i0) * (1 - frac) + sample(i1) * frac).roundToInt().coerceIn(-32768, 32767)
            out[o * 2] = v.toByte()
            out[o * 2 + 1] = (v shr 8).toByte()
        }
        return out
    }
}
