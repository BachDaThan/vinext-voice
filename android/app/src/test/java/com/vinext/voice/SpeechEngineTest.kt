package com.vinext.voice

import com.vinext.voice.SpeechEngine.Outcome
import com.vinext.voice.g2p.SyllableTableG2p
import com.vinext.voice.synth.NanoConfig
import com.vinext.voice.synth.NanoGraphs
import com.vinext.voice.synth.NanoSynthesizer
import com.vinext.voice.synth.NanoVoices
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.ln

/** Everything between a TTS request and PCM, with the networks faked. */
class SpeechEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Says a tone whose length grows with the text. */
    private class FakeGraphs : NanoGraphs {
        val spoken = ArrayList<Int>()
        var steps = 0
        var closed = false
        var onStep: () -> Unit = {}
        var broken = false

        private class Cond(val length: Int) : NanoGraphs.Conditioning {
            override fun close() = Unit
        }

        override fun encode(ids: LongArray, speaker: FloatArray, style: FloatArray) = Cond(ids.size)
        override fun logDuration(cond: NanoGraphs.Conditioning): Float {
            if (broken) error("broken model")
            spoken += (cond as Cond).length
            return ln(cond.length * 0.05f)
        }

        override fun velocity(
            x: FloatArray, frames: Int, t: Float, cond: NanoGraphs.Conditioning,
        ): FloatArray {
            check(!closed) { "used after close" }
            steps++
            onStep()
            return FloatArray(x.size)
        }

        override fun decode(x: FloatArray, frames: Int) =
            FloatArray(frames * 1536) { if (it % 40 < 20) 0.3f else -0.3f }

        override fun close() {
            closed = true
        }
    }

    private class Recorder(private val stopAfter: Int = Int.MAX_VALUE) : SpeechSink {
        var sampleRate = 0
        val pcm = ByteArrayOutputStream()
        val seconds get() = pcm.size() / 2.0 / sampleRate
        private var writes = 0
        override fun start(sampleRate: Int): Boolean {
            this.sampleRate = sampleRate
            return true
        }

        override fun write(pcm: ByteArray): Boolean {
            this.pcm.write(pcm)
            return ++writes < stopAfter
        }
    }

    private val graphs = FakeGraphs()
    private val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())
    private var loads = 0

    private fun engine(store: ModelStore = ModelStore(File(tmp.root, "models"))) = SpeechEngine(
        registry = registry,
        pronunciation = Pronunciation(emptyMap()),
        g2p = SyllableTableG2p.fromAssetFile(TestIo.asset("g2p/vi_syllables.json.gz")),
        presets = NanoVoices.parse(TestIo.asset("voices/nano_voices.bin").readBytes()),
        store = store,
        cache = LruArtifactCache(File(tmp.root, "cache"), 50_000_000),
        loadModel = {
            loads++
            NanoSynthesizer(
                NanoConfig(
                    vocab = ('a'..'z').associate { it.toString() to it.code.toLong() },
                    bos = 1, eos = 2, framesPerSecond = 15.625, cues = emptyMap(),
                    nullSpeaker = FloatArray(192), nullStyle = FloatArray(50 * 256),
                ),
                graphs,
            )
        },
    )

    private fun install(store: ModelStore, id: String, name: String, content: String) {
        val file = File(tmp.root, "src-$name").apply { writeText(content) }
        store.register(
            ModelStore.EngineSpec(
                id, "Apache-2.0", "test",
                listOf(ModelStore.FileSpec(name, file.toURI().toURL().toString())),
            ),
        )
        store.download(id)
    }

    private fun readyEngine() = engine().also { install(it.store, "vieneu-nano", "x.onnx", "x") }

    private val text = "Hôm nay trời đẹp quá, chúng ta đi dạo nhé. " +
        "Ngày mai có thể trời sẽ mưa rất to cho nên đừng quên mang theo áo mưa khi ra khỏi nhà. " +
        "Còn ngày kia thì tôi chưa biết được, để xem dự báo thời tiết nói thế nào rồi hãy tính."

    @Test
    fun missingModelIsReportedBeforeAnySound() {
        val e = engine()
        val out = Recorder()
        assertEquals(Outcome.MODEL_MISSING, e.speak("Xin chào", e.defaultVoice, out))
        assertEquals(0, out.sampleRate)
    }

    @Test
    fun speaksEveryChunkWithPausesAndFreesTheModel() {
        val e = readyEngine()
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak(text, e.defaultVoice, out))
        assertEquals(24_000, out.sampleRate)
        assertEquals(SpeechPlan.of(text).size, graphs.spoken.size)
        val voiced = graphs.spoken.sumOf { it * 0.05 }
        assertTrue("${out.seconds}s vs $voiced", out.seconds > voiced && out.seconds < voiced + 3)
        assertEquals(ModelStore.State.READY, e.store.state("vieneu-nano"))

        e.unloadIfIdle()
        assertTrue(graphs.closed)
    }

    @Test
    fun aRestartedAppFindsTheModel() {
        readyEngine()
        val e = engine(ModelStore(File(tmp.root, "models")))
        assertTrue(e.modelReady())
        assertEquals(Outcome.DONE, e.speak("Xin chào các bạn.", e.defaultVoice, Recorder()))
    }

    @Test
    fun rereadingComesFromTheCache() {
        val e = readyEngine()
        val first = Recorder().also { e.speak(text, e.defaultVoice, it) }
        val steps = graphs.steps
        val again = Recorder().also { e.speak(text, e.defaultVoice, it) }
        assertEquals("nothing rendered again", steps, graphs.steps)
        assertArrayEquals(first.pcm.toByteArray(), again.pcm.toByteArray())
        assertEquals(1, loads)
    }

    @Test
    fun rateChangesTempoAndPitchDoesNot() {
        val e = readyEngine()
        val normal = Recorder().also { e.speak(text, e.defaultVoice, it) }
        val fast = Recorder().also { e.speak(text, e.defaultVoice, it, rate = 2.0) }
        val high = Recorder().also { e.speak(text, e.defaultVoice, it, pitch = 1.5) }
        assertTrue("${fast.seconds}", fast.seconds < normal.seconds * 0.7)
        assertEquals(36_000, high.sampleRate)
        assertEquals(normal.seconds, high.seconds, 0.4)
    }

    @Test
    fun stoppingEndsRenderingAtOnce() {
        val e = readyEngine()
        assertEquals(Outcome.STOPPED, e.speak(text, e.defaultVoice, Recorder(stopAfter = 1)))
        assertEquals(ModelStore.State.READY, e.store.state("vieneu-nano"))

        e.unloadIfIdle()
        val g = readyEngine() // same directory: the package is already there
        var stop = false
        graphs.closed = false
        graphs.steps = 0
        graphs.onStep = { stop = true }
        assertEquals(
            Outcome.STOPPED,
            g.speak("Câu này chưa từng đọc.", g.defaultVoice, Recorder(), stopped = { stop }),
        )
        assertTrue("stopped after ${graphs.steps}", graphs.steps <= 2)
    }

    @Test
    fun deletingWhileSpeakingWaitsForTheSpeaker() {
        val e = readyEngine()
        var deleted: Thread? = null
        graphs.onStep = {
            if (deleted == null) {
                deleted = Thread { e.store.delete("vieneu-nano") }.apply { start() }
                Thread.sleep(50)
            }
        }
        assertEquals(Outcome.DONE, e.speak(text, e.defaultVoice, Recorder()))
        deleted!!.join(10_000)
        assertEquals(ModelStore.State.NOT_DOWNLOADED, e.store.state("vieneu-nano"))
        assertTrue(graphs.closed)
        assertFalse(File(tmp.root, "models/vieneu-nano").exists())
    }

    @Test
    fun aBrokenModelRaisesAndReleasesThePackage() {
        val e = readyEngine()
        graphs.broken = true
        try {
            e.speak(text, e.defaultVoice, Recorder())
            fail("must raise")
        } catch (ex: IllegalStateException) {
            assertEquals("broken model", ex.message)
        }
        assertEquals(ModelStore.State.READY, e.store.state("vieneu-nano"))
    }

    @Test
    fun voicesOfOtherEnginesMapToSimilarNanoVoices() {
        val e = engine()
        assertEquals(11, e.voices().size)
        assertEquals("vieneu-nano:Minh Quân", e.resolve(null, "vi-VN")!!.id)
        assertEquals("vieneu-nano:Adam", e.resolve("vieneu-nano:Adam", "vi")!!.id)
        for (turbo in registry.voices.filter { it.engine == "vieneu-turbo" }) {
            val v = e.resolve(turbo.id, turbo.lang)!!
            assertEquals(turbo.id, turbo.gender, v.entry.gender)
        }
        assertNull(e.resolve("kokoro:af_heart", "en-US"))
        assertNull(e.resolve(null, "ja-JP"))
    }

    @Test
    fun aDownloadedPackAddsItsNanoVoices() {
        val e = readyEngine()
        install(
            e.store, "pack_system", "pack_system.json",
            """{"voices":[
              {"id":"sys_1","name":"Hệ Thống","lang":"vi","gender":"male","age":"teens","style":"x",
               "engine":"vieneu-nano","base_voice":"Adam",
               "dsp":{"pitch_st":12,"speed":1.0,"brightness_db":1.2,"reverb_mix":0.05,"radio":true}},
              {"id":"sys_2","name":"T","lang":"vi","gender":"male","engine":"vieneu-turbo",
               "base_voice":"Hải Đăng","dsp":{}}]}""",
        )
        assertEquals(12, e.voices().size)
        val v = e.resolve("sys_1", "vi")!!
        assertEquals("Adam", v.preset.name)
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak("Nhiệm vụ mới đã được kích hoạt.", v, out))
        assertEquals("+6 semitones at most", 33_941, out.sampleRate)
    }

    @Test
    fun aSlowPhoneSwitchesToFewerSteps() {
        val e = readyEngine()
        graphs.onStep = { Thread.sleep(200) }
        e.speak(text, e.defaultVoice, Recorder(), rate = 4.0)
        val chunks = graphs.spoken.size
        assertTrue("$chunks chunks", chunks >= 3)
        assertEquals("two slow chunks, then the fast mode", 2 * 32 + (chunks - 2) * 16, graphs.steps)
    }
}
