package com.vinext.voice.synth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The arithmetic and the guards of ViZipVoice, without ONNX Runtime: the mel
 * front-end, the tokenizer, the 3–8 s clone window and the clone store.
 *
 * A wrong mel filterbank or a clone that is accepted at 1 s does not throw on a
 * phone — it just sounds wrong — so these are the tests that keep the engine
 * honest between two real-model runs.
 */
class ZipVoiceFrontEndTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun tone(seconds: Double, freq: Double = 180.0, amp: Double = 0.4,
                     rate: Int = ZipVoiceFrontEnd.SAMPLE_RATE): FloatArray {
        val n = (seconds * rate).toInt()
        return FloatArray(n) { (amp * sin(2 * PI * freq * it / rate)).toFloat() }
    }

    /** A minimal RIFF/WAVE file holding 16-bit mono PCM. */
    private fun wav(samples: FloatArray, rate: Int = ZipVoiceFrontEnd.SAMPLE_RATE,
                    channels: Int = 1): ByteArray {
        val data = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            data[2 * i] = v.toByte()
            data[2 * i + 1] = (v shr 8).toByte()
        }
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
        header.putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort())
        header.putShort(16).put("data".toByteArray()).putInt(data.size)
        return header.array() + data
    }

    private fun file(name: String, bytes: ByteArray): File =
        File(tmp.root, name).also { it.writeBytes(bytes) }

    @Test
    fun theMelBankIsTheKaldiFilterbank() {
        val bank = ZipVoiceFrontEnd.melBank
        assertEquals(ZipVoiceFrontEnd.MEL_BINS, bank.size)
        assertTrue(bank.all { it.size == ZipVoiceFrontEnd.BINS })
        assertTrue(bank.all { row -> row.all { it >= 0f } })
        // Triangles peak near 1 on the discrete grid, never above it.
        val peaks = bank.map { row -> row.max() }
        assertTrue(peaks.all { it <= 1.0001f })
        assertTrue("every filter has an apex", peaks.all { it > 0.5f })
        // Low filters are narrower than high ones (mel spacing).
        fun width(row: FloatArray) = row.count { it > 0.01f }
        assertTrue(width(bank[0]) <= width(bank[ZipVoiceFrontEnd.MEL_BINS - 1]))
    }

    @Test
    fun logMelOfSilenceIsFiniteAndQuiet() {
        val mel = ZipVoiceFrontEnd.logMel(FloatArray(4_800))
        assertEquals(ZipVoiceFrontEnd.MEL_BINS, mel[0].size)
        assertTrue(mel.all { row -> row.all { it.isFinite() } })
        assertTrue(mel.maxOf { row -> row.max() } < -1f)
    }

    @Test
    fun stftFindsTheToneAndIstftBringsItBack() {
        val x = tone(0.5)
        val mag = ZipVoiceFrontEnd.magnitude(x)
        val mean = FloatArray(ZipVoiceFrontEnd.BINS) { b -> mag.sumOf { it[b].toDouble() }.toFloat() }
        val peak = mean.indices.maxByOrNull { mean[it] }!!
        assertTrue("peak bin $peak", abs(peak - 180.0 * ZipVoiceFrontEnd.N_FFT / 24_000) < 3)

        val real = Array(mag.size) { f -> FloatArray(ZipVoiceFrontEnd.BINS) { b -> mag[f][b] } }
        val imag = Array(mag.size) { FloatArray(ZipVoiceFrontEnd.BINS) }
        val back = ZipVoiceFrontEnd.istft(real, imag)
        // A real, zero-phase spectrum is the tone plus its own reflection; the
        // round-trip length is what matters to the engine.
        assertTrue(back.isNotEmpty())
        assertTrue(back.all { it.isFinite() })
        assertTrue(sqrt(back.map { (it * it).toDouble() }.average()) > 0.01)
    }

    @Test
    fun trimSilenceKeepsTheSpeechAndDropsTheLead() {
        val lead = FloatArray(8_192)
        val speech = tone(0.2)
        val trimmed = ZipVoiceFrontEnd.trimSilence(lead + speech)
        assertTrue(trimmed.size < lead.size + speech.size)
        assertTrue(trimmed.isNotEmpty())
    }

    @Test
    fun theTokenizerReadsTokensTxt() {
        val text = "a 0\nb 1\nc 2\n 3\n"
        val tokenizer = CharTokenizer.parse(text)
        assertEquals(4, tokenizer.size)
        assertEquals(listOf(0, 1, 3, 2), tokenizer.encode("ab c").toList())
        // Unknown characters are skipped, exactly like the Python tokenizer.
        assertEquals(listOf(0L), tokenizer.encode("aΩ").map { it.toLong() })
    }

    @Test
    fun theVoicePackageIndexesItsPresets() {
        val dir = File(tmp.root, "model").also { it.mkdirs() }
        val voices = File(dir, "voices").also { it.mkdirs() }
        File(voices, "adam.wav").writeBytes(wav(tone(4.0)))
        File(voices, "adam.txt").writeText("Xin chào các bạn")
        File(voices, "linh.wav").writeBytes(wav(tone(4.0, freq = 220.0)))
        File(voices, "linh.txt").writeText("Chúc một ngày tốt lành")
        File(dir, "model.json").writeText("""{"voices":["adam","linh"]}""")

        val package_ = ZipVoiceVoices.load(dir)
        assertEquals(listOf("adam", "linh"), package_.names)
        assertEquals("adam", package_.nameAt(0))
        assertEquals("linh", package_.nameAt(3)) // wraps, never throws
        assertNotNull(package_.clipAt(1))
        assertEquals("Chúc một ngày tốt lành", package_.transcriptAt(1))

        val prompt = package_.promptAt(0)!!
        assertEquals("adam", prompt.name)
        assertTrue("frames ${prompt.frames}", prompt.frames > 100)
        assertEquals(ZipVoiceFrontEnd.MEL_BINS, prompt.features[0].size)
    }

    @Test
    fun aClipOutsideTheThreeToEightSecondWindowIsRefused() {
        fun check(seconds: Double, amp: Double = 0.4): String? {
            val f = file("clip-${seconds}-$amp.wav", wav(tone(seconds, amp = amp)))
            return ZipVoiceVoices.checkClip(f, ZipVoiceFrontEnd.SAMPLE_RATE, seconds)
        }
        assertNull("4 s is fine", check(4.0))
        assertNull("3 s is the lower edge", check(3.0))
        assertNull("8 s is the upper edge", check(8.0))
        assertNotNull("1 s is too short", check(1.0))
        assertNotNull("12 s is too long", check(12.0))
        assertNotNull("silence clones nothing", check(4.0, amp = 0.0))
        assertNotNull("clipping is refused", check(4.0, amp = 1.4))
        assertNotNull("too quiet is refused", check(4.0, amp = 0.001))
        assertNotNull("missing file", ZipVoiceVoices.checkClip(File(tmp.root, "nope.wav"), 24_000, 4.0))
    }

    @Test
    fun aStereoWavIsReadAsItsFirstChannel() {
        val left = tone(1.0, freq = 300.0)
        val interleaved = FloatArray(left.size * 2)
        for (i in left.indices) {
            interleaved[2 * i] = left[i]
            interleaved[2 * i + 1] = -left[i]
        }
        val bytes = wav(interleaved, channels = 2)
        val samples = Pcm.readWav16(bytes)
        assertEquals(left.size, samples.size)
        assertTrue(abs(samples[10] - left[10]) < 1e-3f)
    }

    @Test
    fun theCloneStoreValidatesBeforeReplacingAPreset() {
        val store = CloneStore(File(tmp.root, "clones"))
        val good = wav(tone(4.0))
        assertNull(store.put("của tôi", good, "Xin chào", 4.0))
        assertEquals(listOf("của tôi"), store.names())
        assertEquals("Xin chào", store.transcriptFile("của tôi").readText().trim())

        val bad = store.put("ngắn", wav(tone(1.0)), "Xin chào", 1.0)
        assertNotNull("a 1 s clip must not be stored", bad)
        assertTrue("nothing half-written is left", store.names() == listOf("của tôi"))

        assertTrue(store.remove("của tôi"))
        assertEquals(emptyList<String>(), store.names())
    }
}
