package com.vinext.voice.synth

import com.vinext.voice.EngineCatalog
import com.vinext.voice.LruArtifactCache
import com.vinext.voice.ModelStore
import com.vinext.voice.Pronunciation
import com.vinext.voice.SpeechEngine
import com.vinext.voice.SpeechPlan
import com.vinext.voice.SpeechSink
import com.vinext.voice.TestIo
import com.vinext.voice.VoiceRegistry
import com.vinext.voice.g2p.SyllableTableG2p
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The real model against the Python SDK, on the directory written by
 * scripts/nano_reference.py. Runs when VINEXT_NANO_DIR is set (the `nano-model`
 * CI job); skipped otherwise because the weights are not in the repository.
 */
class NanoModelParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private val voices = NanoVoices.parse(TestIo.asset("voices/nano_voices.bin").readBytes())
    private val g2p = SyllableTableG2p.fromAssetFile(TestIo.asset("g2p/vi_syllables.json.gz"))
    private val pronunciation = Pronunciation.fromJson(TestIo.asset("pronunciation.json").readText())

    @Before
    fun needsTheModel() {
        val path = System.getenv("VINEXT_NANO_DIR")
        assumeTrue("VINEXT_NANO_DIR is not set", !path.isNullOrEmpty())
        dir = File(path!!)
    }

    private fun floats(name: String): FloatArray {
        val bytes = File(dir, name).readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buf.float }
    }

    private fun rms(x: FloatArray) = sqrt(x.sumOf { it.toDouble() * it } / x.size)

    @Test
    fun rendersTheSameAudioAsPython() {
        val noise = floats("noise.f32")
        val cases = JSONArray(File(dir, "cases.json").readText())
        NanoSynthesizer.load(dir, threads = 2).use { model ->
            for (i in 0 until cases.length()) {
                val c = cases.getJSONObject(i)
                val text = c.getString("text")
                val phonemes = SpeechPlan.of(text, pronunciation).joinToString(" ") { g2p.convert(it.text) }
                assertEquals(text, c.getString("phonemes"), phonemes)

                val quality = NanoSynthesizer.Quality.entries.first { it.steps == c.optInt("steps", 16) }
                val got = model.synthesize(
                    phonemes, voices[c.getString("voice")]!!, quality = quality,
                    noise = { x -> noise.copyInto(x, 0, 0, x.size) },
                )!!
                val want = floats(c.getString("wav"))
                assertTrue("$text: ${got.size} vs ${want.size}", abs(got.size - want.size) <= 240)
                val n = minOf(got.size, want.size)
                val error = rms(FloatArray(n) { got[it] - want[it] }) / rms(want)
                report("parity case $i: relative error %.5f, %.2f s".format(error, n / 24000.0))
                assertTrue("$text: relative error $error", error < 0.05)
            }
        }
    }

    /** The whole path a reader app uses; the WAV files are a CI artifact. */
    @Test
    fun readsAPassage() {
        val store = ModelStore(tmp.newFolder("models"))
        store.register(
            ModelStore.EngineSpec(
                "vieneu-nano", "Apache-2.0", "test",
                EngineCatalog.FILES.getValue("vieneu-nano").map {
                    ModelStore.FileSpec(it, File(dir, it).toURI().toURL().toString())
                },
            ),
        )
        store.download("vieneu-nano")
        val engine = SpeechEngine(
            VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText()),
            pronunciation, g2p, voices, store,
            LruArtifactCache(tmp.newFolder("cache"), 100_000_000),
        ) { NanoSynthesizer.load(it, threads = 2) }

        val passage = "Chương 12: Đại chiến.\nNgày 25/12/2026, hắn bước vào sân với 3000 linh thạch. " +
            "\"Ngươi là ai?\" Lão giả hỏi, giọng run run. Không ai trả lời, chỉ có tiếng gió thổi qua mái ngói."
        for ((voice, quality) in listOf(
            "Minh Quân" to NanoSynthesizer.Quality.HIGH,
            "Mai Anh" to NanoSynthesizer.Quality.FAST,
        )) {
            val recorded = ByteArrayOutputStream()
            var rate = 0
            val sink = object : SpeechSink {
                override fun start(sampleRate: Int): Boolean {
                    rate = sampleRate
                    return true
                }

                override fun write(pcm: ByteArray): Boolean {
                    recorded.write(pcm)
                    return true
                }
            }
            val startedAt = System.nanoTime()
            val outcome = engine.speak(
                passage, engine.resolve("vieneu-nano:$voice", "vi")!!, sink,
                quality = quality, adaptive = false,
            )
            val took = (System.nanoTime() - startedAt) / 1e9
            assertEquals(SpeechEngine.Outcome.DONE, outcome)
            val seconds = recorded.size() / 2.0 / rate
            report("$voice $quality: %.1f s of speech in %.1f s".format(seconds, took))
            assertTrue("$seconds s", seconds in 8.0..40.0)
            File(dir, "$quality.wav").writeBytes(wav(recorded.toByteArray(), rate))
        }
    }

    private fun report(line: String) = File(dir, "report.txt").appendText(line + "\n")

    private fun wav(pcm: ByteArray, rate: Int): ByteArray =
        ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size).put(pcm)
            .array()
}
