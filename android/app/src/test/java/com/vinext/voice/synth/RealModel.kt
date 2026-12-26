package com.vinext.voice.synth

import com.vinext.voice.BatteryPolicy.Tier
import com.vinext.voice.EngineCatalog
import com.vinext.voice.LruArtifactCache
import com.vinext.voice.ModelStore
import com.vinext.voice.Pronunciation
import com.vinext.voice.SpeechEngine
import com.vinext.voice.SpeechModel
import com.vinext.voice.SpeechSink
import com.vinext.voice.TestIo
import com.vinext.voice.VoiceRegistry
import com.vinext.voice.g2p.SyllableTableG2p
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The directory written by scripts/{vizipvoice,piper}_reference.py and
 * scripts/kokoro_reference.py: weights,
 * test cases and the audio Python made of them. It is given in
 * VINEXT_MODEL_DIR by the `model` jobs in GitHub Actions; elsewhere the test is
 * skipped, because the weights are not in the repository.
 */
class RealModel {

    val dir: File
    val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())
    val pronunciation = Pronunciation.fromJson(TestIo.asset("pronunciation.json").readText())
    val vietnamese by lazy { SyllableTableG2p.fromAssetFile(TestIo.asset("g2p/vi_syllables.json.gz")) }

    init {
        val path = System.getenv("VINEXT_MODEL_DIR")
        assumeTrue("VINEXT_MODEL_DIR is not set", !path.isNullOrEmpty())
        dir = File(path!!)
    }

    val cases: List<JSONObject>
        get() = JSONArray(File(dir, "cases.json").readText()).let { a -> (0 until a.length()).map(a::getJSONObject) }

    fun report(line: String) = File(dir, "report.txt").appendText(line + "\n")

    fun floats(name: String): FloatArray {
        val bytes = File(dir, name).readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buf.float }
    }

    private fun rms(x: FloatArray) = sqrt(x.sumOf { it.toDouble() * it } / x.size)

    /** How far [got] is from [want], relative to its size. */
    fun error(want: FloatArray, got: FloatArray) = rms(FloatArray(want.size) { got[it] - want[it] }) / rms(want)

    /** [got] must be what Python rendered for [case], but for a few samples at the end. */
    fun compare(case: JSONObject, got: FloatArray, sampleRate: Int) {
        val want = floats(case.getString("wav"))
        val name = case.getString("wav")
        assertTrue("$name: ${got.size} vs ${want.size}", abs(got.size - want.size) <= sampleRate / 100)
        val n = minOf(got.size, want.size)
        val error = error(want.copyOf(n), got)
        report("$name: relative error %.5f, %.2f s".format(error, n / sampleRate.toDouble()))
        assertTrue("$name: relative error $error", error < 0.05)
    }

    /**
     * An engine as in the app, with [engineId] downloaded the way the control
     * panel does it: this also checks the list of files, their sizes and hashes.
     */
    fun app(engineId: String, work: File, load: (File) -> SpeechModel): SpeechEngine {
        val store = ModelStore(File(work, "models"))
        store.register(EngineCatalog.engineSpec(engineId, registry))
        store.download(engineId)
        report("$engineId: ${EngineCatalog.formatSize(store.sizeBytes(engineId))} downloaded")
        return SpeechEngine(
            registry, pronunciation, store, LruArtifactCache(File(work, "cache"), 200_000_000),
        ) { id, dir ->
            assertEquals(engineId, id)
            load(dir)
        }
    }

    /** Speak [text] through [engine]; the WAV file becomes a CI artifact. */
    fun read(engine: SpeechEngine, text: String, voiceId: String, name: String, tier: Tier = Tier.VIZIPVOICE, rate: Double = 1.0): Double {
        val recorded = ByteArrayOutputStream()
        var playedAt = 0
        var firstSound = 0L
        val sink = object : SpeechSink {
            override fun start(sampleRate: Int): Boolean {
                playedAt = sampleRate
                return true
            }

            override fun write(pcm: ByteArray): Boolean {
                if (firstSound == 0L) firstSound = System.nanoTime()
                recorded.write(pcm)
                return true
            }
        }
        val voice = engine.voices().first { it.id == voiceId }
        val startedAt = System.nanoTime()
        val outcome = engine.speak(text, voice, sink, rate = rate, tier = tier, adaptive = false)
        val took = (System.nanoTime() - startedAt) / 1e9
        assertEquals(SpeechEngine.Outcome.DONE, outcome)
        val seconds = recorded.size() / 2.0 / playedAt
        report("$name: %.1f s of speech in %.1f s, first sound after %.1f s".format(seconds, took, (firstSound - startedAt) / 1e9))
        File(dir, "$name.wav").writeBytes(wav(recorded.toByteArray(), playedAt))
        return seconds
    }

    private fun wav(pcm: ByteArray, rate: Int): ByteArray =
        ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size).put(pcm)
            .array()

    companion object {
        const val PASSAGE = "Chương 12: Đại chiến.\nNgày 25/12/2026, hắn bước vào sân với 3000 linh thạch. " +
            "\"Ngươi là ai?\" Lão giả hỏi, giọng run run. Không ai trả lời, chỉ có tiếng gió thổi qua mái ngói."
    }
}
