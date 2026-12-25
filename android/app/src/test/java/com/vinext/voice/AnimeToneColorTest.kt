package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Anime tone-color reference clips (Hạng mục 1.2): WAV PCM16 decode,
 * stereo downmix, resample, 3–8 s clamp, fail-loud rejection of anything
 * that is not a usable WAV. The clip gates every tone-colored utterance,
 * so corrupt input must throw here, never reach the STFT.
 */
class AnimeToneColorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun le16(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
    }

    private fun le32(out: ByteArrayOutputStream, v: Long) {
        for (i in 0..3) out.write(((v shr (8 * i)) and 0xFF).toInt())
    }

    /** Build a WAV; [junkChunk] inserts an odd-sized JUNK chunk before data. */
    private fun wav(
        channels: Int,
        rate: Int,
        frames: Int,
        format: Int = 1,
        bits: Int = 16,
        junkChunk: Boolean = false,
        sampleAt: (frame: Int, channel: Int) -> Int = { _, _ -> 1000 },
    ): ByteArray {
        val data = ByteArrayOutputStream()
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                val s = sampleAt(f, c)
                data.write(s and 0xFF); data.write((s shr 8) and 0xFF)
            }
        }
        val body = data.toByteArray()
        val bytesPerFrame = channels * 2
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        val junk = if (junkChunk) 8 + 3 + 1 else 0 // header + 3 bytes + pad
        le32(out, (4 + (8 + 16) + junk + (8 + body.size)).toLong())
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        le32(out, 16)
        le16(out, format); le16(out, channels)
        le32(out, rate.toLong())
        le32(out, (rate * bytesPerFrame).toLong())
        le16(out, bytesPerFrame); le16(out, bits)
        if (junkChunk) {
            out.write("JUNK".toByteArray(Charsets.US_ASCII))
            le32(out, 3)
            out.write(byteArrayOf(1, 2, 3, 0)) // 3 payload bytes + word pad
        }
        out.write("data".toByteArray(Charsets.US_ASCII))
        le32(out, body.size.toLong())
        out.write(body)
        return out.toByteArray()
    }

    private fun fileOf(bytes: ByteArray, name: String = "clip.wav"): File =
        File(tmp.root, name).apply { writeBytes(bytes) }

    private fun sample(bytes: ByteArray, frame: Int): Int =
        (bytes[frame * 2].toInt() and 0xFF) or (bytes[frame * 2 + 1].toInt() shl 8)

    @Test
    fun loadsMonoFourSecondsAtNativeRate() {
        val clip = AnimeToneColor.loadWav(fileOf(wav(1, 24_000, 24_000 * 4)), 24_000)
        assertEquals(24_000, clip.sampleRate)
        assertEquals(4.0, clip.seconds, 1e-9)
        assertEquals(24_000 * 4 * 2, clip.pcm16.size)
        assertEquals(1000, sample(clip.pcm16, 0))
    }

    @Test
    fun stereoDownmixAveragesChannels() {
        val bytes = wav(2, 24_000, 24_000 * 4) { _, ch -> if (ch == 0) 1000 else 3000 }
        val (pcm, rate) = AnimeToneColor.decodePcm16Wav(bytes)
        assertEquals(24_000, rate)
        assertEquals(24_000 * 4, pcm.size / 2)
        assertEquals(2000, sample(pcm, 10))
    }

    @Test
    fun resample48kTo24kKeepsDuration() {
        val bytes = wav(1, 48_000, 48_000 * 4) { _, _ -> 10000 }
        val clip = AnimeToneColor.loadWav(fileOf(bytes), 24_000)
        assertEquals(24_000, clip.sampleRate)
        assertEquals(4.0, clip.seconds, 0.01)
        assertEquals(10000, sample(clip.pcm16, 12345))
    }

    @Test
    fun overlongClipIsClampedToEightSeconds() {
        val clip = AnimeToneColor.loadWav(fileOf(wav(1, 24_000, 24_000 * 12)), 24_000)
        assertEquals(8.0, clip.seconds, 1e-9)
        assertEquals(24_000 * 8 * 2, clip.pcm16.size)
    }

    @Test
    fun exactlyThreeSecondsPasses() {
        val clip = AnimeToneColor.loadWav(fileOf(wav(1, 24_000, 24_000 * 3)), 24_000)
        assertEquals(3.0, clip.seconds, 1e-9)
    }

    @Test
    fun shortClipIsRejectedLoudly() {
        try {
            AnimeToneColor.loadWav(fileOf(wav(1, 24_000, 24_000 * 2)), 24_000)
            fail("a 2 s clip must be rejected")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("3 giây"))
        }
    }

    @Test
    fun nonWavBytesAreRejected() {
        try {
            AnimeToneColor.loadWav(fileOf("đây không phải wav".toByteArray(), "x.bin"), 24_000)
            fail("non-WAV must be rejected")
        } catch (expected: IOException) {
            // expected
        }
    }

    @Test
    fun eightBitAndFloatAndTriChannelAreRejected() {
        for ((name, bytes) in listOf(
            "8bit" to wav(1, 24_000, 24_000 * 4, bits = 8),
            "float" to wav(1, 24_000, 24_000 * 4, format = 3),
            "3ch" to wav(3, 24_000, 24_000 * 4),
        )) {
            try {
                AnimeToneColor.decodePcm16Wav(bytes)
                fail("$name must be rejected")
            } catch (expected: IOException) {
                // expected
            }
        }
    }

    @Test
    fun junkChunkBeforeDataIsSkipped() {
        val bytes = wav(1, 24_000, 24_000 * 4, junkChunk = true) { _, _ -> 777 }
        val clip = AnimeToneColor.loadWav(fileOf(bytes), 24_000)
        assertEquals(777, sample(clip.pcm16, 42))
    }

    @Test
    fun missingFileAndBadTargetRateThrow() {
        try {
            AnimeToneColor.loadWav(File(tmp.root, "không-có.wav"), 24_000)
            fail("missing file must throw")
        } catch (expected: IOException) {
            // expected
        }
        try {
            AnimeToneColor.loadWav(fileOf(wav(1, 24_000, 24_000 * 4)), 100)
            fail("targetRate out of range must throw")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
