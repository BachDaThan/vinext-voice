package com.vinext.voice

import com.vinext.voice.BatteryPolicy.Tier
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        var writes = 0
            private set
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

    /** Turbo and Kokoro: every chunk is three pieces of a tone. */
    private inner class FakeModel(private val sampleRate: Int) : SpeechModel {
        override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
            requests += request
            val samples = (request.text.length * 0.05 / request.tempo * sampleRate).toInt()
            repeat(3) {
                Thread.sleep(renderMillis)
                emit(FloatArray(samples / 3) { i -> if (i % 40 < 20) 0.3f else -0.3f })
            }
            return true
        }

        override fun close() = Unit
    }

    private val requests = ArrayList<SpeechModel.Request>()
    private var renderMillis = 0L

    private fun engine(
        store: ModelStore = ModelStore(File(tmp.root, "models")),
        threadCount: () -> Int = { 2 },
        clock: () -> Long = { System.nanoTime() },
        loadWithThreads: ((String, File, Int) -> SpeechModel)? = null,
        diagnostics: (String) -> Unit = {},
    ) = SpeechEngine(
        registry = registry,
        pronunciation = Pronunciation(emptyMap()),
        store = store,
        cache = LruArtifactCache(File(tmp.root, "cache"), 50_000_000),
        threadCount = threadCount,
        clock = clock,
        loadWithThreads = loadWithThreads,
        diagnostics = diagnostics,
    ) { id, _ ->
        loads++
        when (id) {
            "vieneu-turbo" -> FakeModel(48_000)
            "kokoro" -> FakeModel(24_000)
            else -> NanoModel(
                NanoSynthesizer(
                    NanoConfig(
                        vocab = ('a'..'z').associate { it.toString() to it.code.toLong() },
                        bos = 1, eos = 2, framesPerSecond = 15.625, cues = emptyMap(),
                        nullSpeaker = FloatArray(192), nullStyle = FloatArray(50 * 256),
                    ),
                    graphs,
                ),
                SyllableTableG2p.fromAssetFile(TestIo.asset("g2p/vi_syllables.json.gz")),
                NanoVoices.parse(TestIo.asset("voices/nano_voices.bin").readBytes()),
            )
        }
    }

    private fun SpeechEngine.also(engineId: String) = also { install(it.store, engineId, "$engineId.onnx", "x") }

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
        assertTrue(e.ready("vieneu-nano"))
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
    fun pinnedNanoSurvivesVoiceAndEngineChanges() {
        val e = readyEngine().also("vieneu-turbo")
        e.pin("vieneu-nano")
        val adam = e.resolve("vieneu-nano:Adam", "vi")!!
        val maiAnh = e.resolve("vieneu-nano:Mai Anh", "vi")!!

        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào Adam.", adam, Recorder(), tier = Tier.NANO, adaptive = false),
        )
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào Hải Đăng.", e.defaultVoice, Recorder(), tier = Tier.TURBO, adaptive = false),
        )
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào Mai Anh.", maiAnh, Recorder(), tier = Tier.NANO, adaptive = false),
        )
        assertEquals("Nano and Turbo each load once", 2, loads)

        e.unloadIfIdle()
        assertFalse("pinned Nano stays resident", graphs.closed)
        e.unpin("vieneu-nano")
        e.unloadIfIdle()
        assertTrue("unpin releases Nano on idle", graphs.closed)
    }

    @Test
    fun previewRetentionAvoidsReloadAndHonoursItsOwner() {
        val e = engine().also("vieneu-turbo")
        assertEquals(0, loads)
        val oldLease = e.retainPreview("vieneu-turbo")
        val currentLease = e.retainPreview("vieneu-turbo")
        assertEquals("retention does not warm or load a model", 0, loads)

        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview.", e.defaultVoice, Recorder(), tier = Tier.TURBO, adaptive = false),
        )
        assertEquals(1, loads)
        oldLease.close() // an older Activity must not release the current lease
        e.unloadIfIdle()
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview lần hai.", e.defaultVoice, Recorder(), tier = Tier.TURBO, adaptive = false),
        )
        assertEquals("the current preview lease kept Turbo resident", 1, loads)

        currentLease.close()
        e.unloadIfIdle()
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview lần ba.", e.defaultVoice, Recorder(), tier = Tier.TURBO, adaptive = false),
        )
        assertEquals("release returns Turbo to on-demand loading", 2, loads)
        currentLease.close() // closing a lease twice is harmless
    }

    @Test
    fun previewRetentionSurvivesLoadingAnotherEngine() {
        val e = engine().also("vieneu-turbo").also("kokoro")
        val retention = e.retainPreview("vieneu-turbo")
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview.", e.defaultVoice, Recorder(), tier = Tier.TURBO, adaptive = false),
        )
        assertEquals(
            Outcome.DONE,
            e.speak("Hello from another engine.", e.resolve(null, "en-US")!!, Recorder()),
        )
        assertEquals(2, loads)
        e.unloadIfIdle()
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview lần hai.", e.defaultVoice, Recorder(), tier = Tier.TURBO, adaptive = false),
        )
        assertEquals("loading Kokoro did not evict the preview Turbo", 2, loads)
        retention.close()
        e.unloadIfIdle()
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
    fun cancelAllDoesNotWaitForAStuckRenderer() {
        val e = readyEngine()
        val rendering = CountDownLatch(1)
        val releaseRenderer = CountDownLatch(1)
        graphs.onStep = {
            rendering.countDown()
            releaseRenderer.await(5, TimeUnit.SECONDS)
        }
        val outcome = arrayOfNulls<Outcome>(1)
        val request = Thread {
            outcome[0] = e.speak(text, e.defaultVoice, Recorder())
        }
        request.start()
        assertTrue("renderer did not start", rendering.await(5, TimeUnit.SECONDS))

        e.cancelAll()
        request.join(2_000)
        assertFalse("cancelled request stayed blocked", request.isAlive)
        assertEquals(Outcome.STOPPED, outcome[0])

        releaseRenderer.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!graphs.closed && System.nanoTime() < deadline) {
            e.unloadIfIdle()
            Thread.sleep(10)
        }
        assertTrue("renderer cleanup did not finish", graphs.closed)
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
    fun everyLanguageOfTheRegistryHasAVoice() {
        val e = engine()
        assertEquals(90, e.voices().size)
        assertEquals("vieneu-turbo:Hải Đăng", e.resolve(null, "vi-VN")!!.id)
        assertEquals("vieneu-turbo:Hải Đăng", e.resolve(null, "")!!.id)
        assertEquals("vieneu-nano:Adam", e.resolve("vieneu-nano:Adam", "vi")!!.id)
        assertEquals("kokoro:af_heart", e.resolve(null, "en-US")!!.id)
        assertEquals("en-GB", e.resolve(null, "en-GB")!!.entry.lang)
        for (lang in listOf("ja", "zh", "es", "fr", "hi", "it", "pt")) {
            assertTrue(lang, e.resolve(null, lang)!!.entry.lang.startsWith(lang))
        }
        val named = e.resolve("vieneu-nano:Adam", "vi")!!
        assertEquals(named.id, e.resolve(named.platformName, "vi")!!.id)
        assertNull(e.resolve(null, "de-DE"))
        assertFalse(e.canSpeak(e.defaultVoice))
        assertEquals(Outcome.MODEL_MISSING, e.speak("Hello", e.resolve(null, "en")!!, Recorder()))
    }

    @Test
    fun theTierSelectsTurboOrNano() {
        val e = readyEngine()
        val haiDang = e.defaultVoice
        fun engineFor(tier: Tier) = e.voiceFor(haiDang, tier, adaptive = true)!!.engine
        assertEquals("without Turbo", "vieneu-nano", engineFor(Tier.TURBO))
        e.also("vieneu-turbo")
        assertEquals("vieneu-turbo", engineFor(Tier.TURBO))
        assertEquals("vieneu-nano", engineFor(Tier.NANO))
        // A Nano voice stays what the user picked.
        assertEquals("Ái Hân", e.voiceFor(e.resolve("vieneu-nano:Ái Hân", "vi")!!, Tier.TURBO, true)!!.entry.voice)

        for (turbo in registry.voices.filter { it.engine == "vieneu-turbo" }) {
            val v = e.voiceFor(e.resolve(turbo.id, turbo.lang)!!, Tier.NANO, true)!!
            assertEquals(turbo.id, turbo.gender, v.entry.gender)
        }
        val adam = e.voiceFor(e.resolve("vieneu-turbo:Adam", "vi")!!, Tier.NANO, true)!!
        assertEquals("vieneu-nano:Adam", adam.id)

        e.store.delete("vieneu-nano")
        assertEquals("only Turbo is there", "vieneu-turbo", engineFor(Tier.NANO))
        assertEquals("vieneu-turbo", e.voiceFor(e.resolve("vieneu-nano:Ái Hân", "vi")!!, Tier.TURBO, true)!!.engine)
    }

    @Test
    fun turboStreamsAt48kHz() {
        val e = engine().also("vieneu-turbo")
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak(text, e.defaultVoice, out, rate = 1.25))
        assertEquals(48_000, out.sampleRate)
        assertEquals(SpeechPlan.of(text).map { it.text }, requests.map { it.text })
        assertTrue(requests.all { it.tempo == 1.25 && it.voice.voice == "Hải Đăng" })
        assertTrue("${out.writes} writes", out.writes >= 3 * requests.size)
    }

    @Test
    fun aPhoneTooSlowForTurboUsesNanoNextTime() {
        val e = readyEngine().also("vieneu-turbo")
        renderMillis = 700
        e.speak(text, e.defaultVoice, Recorder(), rate = 4.0)
        assertEquals("vieneu-nano", e.voiceFor(e.defaultVoice, Tier.TURBO, adaptive = true)!!.engine)
        assertEquals("the user insists", "vieneu-turbo", e.voiceFor(e.defaultVoice, Tier.TURBO, adaptive = false)!!.engine)
        var selected: String? = null
        assertEquals(
            Outcome.DONE,
            e.speak(
                text, e.defaultVoice, Recorder(), rate = 4.0, adaptive = true,
                onEngineSelected = { selected = it },
            ),
        )
        assertEquals("the adaptive callback reports Nano too", "vieneu-nano", selected)
    }

    @Test
    fun pinnedWarmUpRunsSilentInferenceAndReleasesItsLease() {
        val e = readyEngine()
        e.pin("vieneu-nano")
        val stepped = CountDownLatch(1)
        graphs.onStep = { stepped.countDown() }
        e.warmUp()
        assertTrue("warm-up did not render", stepped.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (e.store.state("vieneu-nano") == ModelStore.State.IN_USE &&
            System.nanoTime() < deadline
        ) Thread.sleep(10)
        assertEquals(ModelStore.State.READY, e.store.state("vieneu-nano"))
        assertEquals(1, graphs.spoken.size)
        assertEquals(1, loads)
        e.unpin("vieneu-nano")
        e.unloadIfIdle()
        assertTrue(graphs.closed)
    }

    @Test
    fun legacySinkGetsAnIndependentPcmCopy() {
        val source = byteArrayOf(1, 2, 3, 4)
        var retained: ByteArray? = null
        val sink = object : SpeechSink {
            override fun start(sampleRate: Int) = true
            override fun write(pcm: ByteArray): Boolean {
                retained = pcm
                return true
            }
        }
        sink.write(PcmSlice(source))
        assertTrue(retained !== source)
        assertArrayEquals(source, retained!!)
    }

    @Test
    fun pcmHandoffReusesABufferAfterTheSinkReturns() {
        val e = readyEngine()
        val identities = ArrayList<ByteArray>()
        val sink = object : SpeechSink {
            override fun start(sampleRate: Int) = true
            override fun write(pcm: ByteArray): Boolean = write(PcmSlice(pcm))
            override fun write(pcm: PcmSlice): Boolean {
                assertTrue(pcm.length <= pcm.data.size)
                identities += pcm.data
                return true
            }
        }
        assertEquals(
            Outcome.DONE,
            e.speak(text, e.defaultVoice, sink, tier = Tier.NANO),
        )
        assertTrue("expected several PCM writes", identities.size > 1)
        val counts = java.util.IdentityHashMap<ByteArray, Int>()
        identities.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        assertTrue("the released array was not reused", counts.values.any { it > 1 })
    }

    @Test
    fun ttfaMeasuresTheFirstSuccessfulPcmHandoff() {
        val times = ArrayDeque(listOf(1_000_000L, 3_500_000L))
        val e = engine(clock = { times.removeFirst() }).also("vieneu-nano")
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào.", e.defaultVoice, Recorder(), tier = Tier.NANO),
        )
        assertEquals(2L, e.lastTtfaMillis())
    }

    @Test
    fun phaseDiagnosticsCoverLoadRenderDspAndFirstPcm() {
        val messages = Collections.synchronizedList(ArrayList<String>())
        val e = engine(diagnostics = { messages += it }).also("vieneu-turbo")
        val coloured = SpeechFx.apply(setOf(SpeechFx.REVERB), e.defaultVoice)
        assertEquals(Outcome.DONE, e.speak("Xin chào", coloured, Recorder()))
        assertTrue(messages.toString(), messages.any { it == "load vieneu-turbo start" })
        assertTrue(messages.toString(), messages.any { "model=vieneu-turbo readyMs=" in it })
        assertTrue(messages.toString(), messages.any { "renderMs=" in it })
        assertTrue(messages.toString(), messages.any { "dspMs=" in it })
        assertTrue(messages.toString(), messages.any { "audio firstPcm ttfaMs=" in it })
    }

    @Test
    fun changedThreadPolicyReloadsBetweenRenders() {
        var threads = 1
        val loaded = ArrayList<Int>()
        val e = engine(
            threadCount = { threads },
            loadWithThreads = { _, _, count ->
                loaded += count
                FakeModel(24_000)
            },
        ).also("vieneu-nano")
        assertEquals(Outcome.DONE, e.speak("Xin chào.", e.defaultVoice, Recorder(), tier = Tier.NANO))
        threads = 2
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào lần hai.", e.defaultVoice, Recorder(), tier = Tier.NANO),
        )
        assertEquals(listOf(1, 2), loaded)
    }

    @Test
    fun kokoroReadsForeignTextAsItIs() {
        val e = engine().also("kokoro")
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak("In 1995 it cost \$5. 「猫」", e.resolve(null, "en")!!, out))
        assertEquals(24_000, out.sampleRate)
        assertEquals("In 1995 it cost \$5. 「猫」", requests.single().text)
    }

    @Test
    fun aDownloadedPackAddsItsVoices() {
        val e = readyEngine()
        install(
            e.store, "pack_system", "pack_system.json",
            """{"voices":[
              {"id":"sys_1","name":"Hệ Thống","lang":"vi","gender":"male","age":"teens","style":"x",
               "engine":"vieneu-nano","base_voice":"Adam",
               "dsp":{"pitch_st":12,"speed":1.0,"brightness_db":1.2,"reverb_mix":0.05,"radio":true}},
              {"id":"sys_2","name":"T","lang":"vi","gender":"male","engine":"vieneu-turbo",
               "base_voice":"Hải Đăng","dsp":{"pitch_st":-3}},
              {"id":"sys_3","name":"?","lang":"vi","engine":"vieneu-turbo","base_voice":"Ai đó","dsp":{}}]}""",
        )
        assertEquals(92, e.voices().size)
        val v = e.resolve("sys_1", "vi")!!
        assertEquals("Adam", v.entry.voice)
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak("Nhiệm vụ mới đã được kích hoạt.", v, out))
        assertEquals("+6 semitones at most", 33_941, out.sampleRate)
        // On Nano a Turbo seed keeps its colour and gets a similar speaker.
        val low = Recorder()
        assertEquals(Outcome.DONE, e.speak("Xin chào các bạn.", e.resolve("sys_2", "vi")!!, low))
        assertEquals(20_182, low.sampleRate)
    }

    @Test
    fun everyShippedSeedHasABaseVoice() {
        val e = engine()
        for (pack in registry.packs) {
            install(e.store, pack.id, "${pack.id}.json", TestIo.repoFile(pack.file).readText())
        }
        assertEquals(90 + 1000, e.voices().size)
        assertEquals("ids are unique", 1090, e.voices().map { it.id }.toSet().size)
        assertTrue(registry.packs.none(e::outdated))
    }

    @Test
    fun engineSelectionCallbackReportsNanoForTurboPackFallback() {
        val e = readyEngine()
        install(
            e.store, "pack_system", "pack_system.json",
            """{"voices":[
              {"id":"sys_turbo","name":"Turbo pack","lang":"vi","gender":"male",
               "engine":"vieneu-turbo","base_voice":"Hải Đăng","dsp":{"pitch_st":-3}}]}""",
        )
        val packed = e.resolve("sys_turbo", "vi")!!
        val out = Recorder()
        var selected: String? = null
        assertEquals(
            Outcome.DONE,
            e.speak(
                "Xin chào", packed, out, tier = Tier.TURBO, adaptive = false,
                onEngineSelected = { selected = it },
            ),
        )
        assertEquals("the missing Turbo pack falls back to the installed Nano", "vieneu-nano", selected)
        assertEquals("the pack's DSP colour is retained", 20_182, out.sampleRate)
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
