package com.vinext.voice

import com.vinext.voice.BatteryPolicy.Tier
import com.vinext.voice.SpeechEngine.Outcome
import com.vinext.voice.SpeechFx.BRIGHT
import com.vinext.voice.SpeechFx.RADIO
import com.vinext.voice.SpeechFx.REVERB
import com.vinext.voice.synth.Pcm
import com.vinext.voice.synth.StreamingVoiceFx
import com.vinext.voice.synth.VoiceDsp
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import kotlin.math.abs
import kotlin.math.sin

/** What a dubbing app does: another character and another effect per line. */
class SpeechFxTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private var loads = 0
    private var renders = 0

    /** Two pieces of a tone, loud and with a NaN in it. */
    private inner class Tone : SpeechModel {
        override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
            log += "render on ${Thread.currentThread().name}"
            renders++
            repeat(2) { emit(FloatArray(9_000) { i -> if (i == 77) Float.NaN else 0.95f * sin(i * 0.11f) }) }
            return true
        }

        override fun close() = Unit
    }

    private class Out : SpeechSink {
        val pcm = ByteArrayOutputStream()
        val samples get() = Pcm.fromPcm16(pcm.toByteArray())
        override fun start(sampleRate: Int) = true
        override fun write(pcm: ByteArray) = true.also { this.pcm.write(pcm, 0, pcm.size) }
    }

    private val engine by lazy {
        SpeechEngine(
            registry = registry,
            pronunciation = Pronunciation(emptyMap()),
            store = ModelStore(File(tmp.root, "models")),
            cache = LruArtifactCache(File(tmp.root, "cache"), 50_000_000),
            prioritize = { log += "prioritize $it on ${Thread.currentThread().name}" },
        ) { id, _ ->
            log += "load $id on ${Thread.currentThread().name}"
            loads++
            Tone()
        }
    }

    private fun install(id: String, content: String = "x") {
        val file = File(tmp.root, "src-$id.json").apply { writeText(content) }
        val spec = ModelStore.FileSpec("$id.json", file.toURI().toURL().toString())
        engine.store.register(ModelStore.EngineSpec(id, "Apache-2.0", "test", listOf(spec)))
        engine.store.download(id)
    }

    private fun installAllPacks() =
        registry.packs.forEach { install(it.id, TestIo.repoFile(it.file).readText()) }

    /** The line every test speaks: one short Vietnamese question. */
    private val spoken = "Mình phải làm sao đây?"

    private fun say(voice: SpeechVoice, vararg fx: SpeechFx, tier: Tier = Tier.VIZIPVOICE) = Out().also {
        assertEquals(Outcome.DONE, engine.speak(spoken, SpeechFx.apply(fx.toSet(), voice), it, tier = tier))
    }

    @Test
    fun readsTheParameterOfTheRequest() {
        fun of(vararg params: Pair<String, String>) = SpeechFx.of(params.toMap()::get)
        assertEquals(emptySet<SpeechFx>(), of())
        assertEquals(emptySet<SpeechFx>(), of("voiceName" to "reverb"))
        assertEquals(setOf(REVERB), of("fx" to "reverb"))
        assertEquals(setOf(RADIO), of("fx" to "radio"))
        assertEquals(setOf(BRIGHT), of("fx" to "bright"))
        assertEquals("the HashMap version of speak()", setOf(RADIO), of("com.vinext.voice:fx" to "radio"))
    }

    @Test
    fun severalEffectsAndOddSpellings() {
        assertEquals(setOf(REVERB, BRIGHT), SpeechFx.parse(" Bright + REVERB "))
        assertEquals(setOf(REVERB, RADIO), SpeechFx.parse("reverb,radio,reverb"))
        assertEquals("unknown names are skipped", setOf(RADIO), SpeechFx.parse("echo;radio"))
        for (none in listOf(null, "", "none", "reverberation", "\u0000", "🎧", "x".repeat(100_000))) {
            assertEquals(emptySet<SpeechFx>(), SpeechFx.parse(none))
        }
    }

    @Test
    fun effectsAddToTheVoiceAndStayInItsLimits() {
        val entry = registry.voices.first()
        fun dsp(own: VoiceDsp, vararg fx: SpeechFx) = SpeechFx.apply(fx.toSet(), SpeechVoice(entry, own)).dsp
        val plain = SpeechVoice(entry, VoiceDsp())
        assertSame(plain, SpeechFx.apply(emptySet(), plain))
        assertEquals(VoiceDsp(reverbMix = 0.30), dsp(VoiceDsp(), REVERB))
        assertEquals("a hall stays a hall", 0.45, dsp(VoiceDsp(reverbMix = 0.45), REVERB).reverbMix, 0.0)
        assertEquals(6.0, dsp(VoiceDsp(brightnessDb = 5.5), BRIGHT).brightnessDb, 0.0)
        val low = VoiceDsp(pitchSemitones = -4.0, speed = 0.9)
        assertEquals(low.copy(radio = true), dsp(low, RADIO))
    }

    @Test
    fun anEffectIsHeardAndNeedsNoSecondRendering() {
        install("vizipvoice")
        val voice = engine.defaultVoice
        val plain = say(voice)
        val heard = listOf(arrayOf(REVERB), arrayOf(RADIO), arrayOf(BRIGHT), arrayOf(REVERB, RADIO, BRIGHT)).map { say(voice, *it) }
        assertEquals("one rendering for five versions", 1, renders)
        val all = heard + plain
        assertEquals("all differ", 5, all.map { it.pcm.toByteArray().toList() }.toSet().size)
        for (out in all) {
            assertEquals(plain.pcm.size(), out.pcm.size())
            assertTrue(out.samples.all { abs(it) <= 0.999f })
        }
        assertArrayEquals("no effect is left behind", plain.pcm.toByteArray(), say(voice).pcm.toByteArray())
    }

    @Test
    fun pooledColourMatchesWholeChunkDspBytes() {
        install("vizipvoice")
        val coloured = say(engine.defaultVoice, REVERB)
        val plain = say(engine.defaultVoice)
        // Tone emits two pieces of 9,000 samples per chunk; the engine colours
        // exactly those bytes and appends the planned pause afterwards as
        // silence, uncoloured - so the comparison stops at the model's output.
        val chunks = SpeechPlan.of(spoken).size
        assertEquals("one chunk for one short line", 1, chunks)
        val chunkBytes = 2 * 9_000 * 2
        assertTrue("the pause is appended after the model output",
            plain.pcm.size() > chunkBytes)
        // The rate the engine really colours at: vizipvoice runs at 24 kHz.
        val rate = engine.baseSampleRate("vizipvoice")
        val plainChunk = plain.pcm.toByteArray().copyOf(chunkBytes)
        val expected = Pcm.toPcm16(
            VoiceDsp(reverbMix = 0.30).colour(Pcm.fromPcm16(plainChunk), rate),
        )
        // The streamed colour must equal the offline one sample for sample.
        // Until it does, say where and by how much instead of a bare index.
        val got = coloured.pcm.toByteArray().copyOf(expected.size)
        if (!expected.contentEquals(got)) {
            val diffs = expected.indices.zip(got.toList())
                .filter { (i, b) -> expected[i] != b }
                .take(6)
                .joinToString { (i, b) -> "[$i] ${expected[i]} vs $b" }
            org.junit.Assert.fail(
                "streamed colour differs: plain=${plain.pcm.size()}B in $chunks chunk(s), " +
                    "chunk=$chunkBytes B at $rate Hz, renders=$renders, first: $diffs",
            )
        }
        assertArrayEquals(coloured.pcm.toByteArray(), say(engine.defaultVoice, REVERB).pcm.toByteArray())
        assertEquals("the plain and coloured versions share one render", 1, renders)
    }

    /**
     * The engine promises that a streamed colour equals the offline one
     * ([StreamingVoiceFx]'s block-invariance). Test the processor itself as
     * well, so a mismatch says whether the filter or the engine's chunk
     * plumbing is wrong: no clipping here, so the offline gain stays 1.0.
     */
    @Test
    fun theStreamingProcessorMatchesTheOfflineColour() {
        val rate = 24_000
        val quiet = FloatArray(9_000) { i -> if (i == 77) Float.NaN else 0.2f * sin(i * 0.11f) }
        val offline = VoiceDsp(reverbMix = 0.30).colour(quiet.copyOf(), rate)
        val fx = StreamingVoiceFx.create(VoiceDsp(reverbMix = 0.30), rate)!!
        val streamed = FloatArray(quiet.size)
        for (at in 0 until quiet.size step 2_400) {
            val end = minOf(at + 2_400, quiet.size)
            fx.process(quiet.copyOfRange(at, end)).copyInto(streamed, at)
        }
        fx.close()
        val worst = offline.indices.maxByOrNull { abs(offline[it] - streamed[it]) }!!
        assertEquals("worst sample $worst", offline[worst].toDouble(), streamed[worst].toDouble(), 1e-6)
        assertArrayEquals(Pcm.toPcm16(offline), Pcm.toPcm16(streamed))
    }

    /** The first time and from the cache: the same bytes, for plain and coloured voices. */
    @Test
    fun aCachedEffectSoundsLikeTheFirst() {
        install("vizipvoice")
        val first = say(engine.defaultVoice, REVERB)
        assertArrayEquals(first.pcm.toByteArray(), say(engine.defaultVoice, REVERB).pcm.toByteArray())
        assertEquals(1, renders)
    }

    @Test
    fun theEffectSurvivesTheChangeToNano() {
        install("piper-vi")
        val thinking = SpeechFx.apply(setOf(REVERB), engine.defaultVoice)
        val stand = engine.voiceFor(thinking, Tier.PIPER, adaptive = true)!!
        assertEquals("piper-vi", stand.engine)
        assertEquals(0.30, stand.dsp.reverbMix, 0.0)
        // Remembered, but not together with the effect of an earlier line.
        assertEquals(VoiceDsp(), engine.voiceFor(engine.defaultVoice, Tier.PIPER, adaptive = true)!!.dsp)
    }

    /** The threads of ONNX Runtime inherit the priority of the one that loads. */
    @Test
    fun thePriorityIsSetBeforeTheModelLoads() {
        install("piper-vi")
        say(engine.defaultVoice, tier = Tier.PIPER)
        val on = "on vinext-render"
        assertEquals(listOf("prioritize piper-vi $on", "load piper-vi $on", "render $on"), log)
        install("vizipvoice")
        say(engine.defaultVoice)
        assertEquals("prioritize vizipvoice $on", log[3])
    }

    @Test
    fun aThousandCharactersTakeTurns() {
        installAllPacks()
        install("vizipvoice")
        engine.warmUp()
        val ids = engine.voices().map { it.id }
        assertEquals(87 + 1000, ids.size)
        val cast = ids.shuffled(kotlin.random.Random(3))
        val lists = registry.packs.map { JSONObject(TestIo.repoFile(it.file).readText()).getJSONArray("voices") }
        fun millis(n: Int, lookUp: (String) -> Any?): Double {
            repeat(2) { cast.take(n).forEach { id -> assertNotNull(lookUp(id)) } } // warm the JVM up
            val start = System.nanoTime()
            cast.take(n).forEach { lookUp(it) }
            return (System.nanoTime() - start) / 1e6 / n
        }
        val all = engine.voices()
        val json = millis(300) { id ->
            lists.firstNotNullOfOrNull { l -> (0 until l.length()).firstOrNull { l.getJSONObject(it).getString("id") == id } }
                ?: registry.byId(id)
        }
        val scan = millis(87 + 1000) { id -> all.firstOrNull { it.id == id } }
        val map = millis(87 + 1000) { engine.resolve(it, "vi") }
        println("finding a voice by name: JSON %.5f ms, list %.5f ms, hash map %.5f ms".format(json, scan, map))
        assertTrue("$map", map < 0.1)

        // Thirty characters of one engine, an effect on every second line.
        val vi = cast.mapNotNull(engine::voice).filter { it.engine == "vizipvoice" }.take(30)
        vi.forEachIndexed { i, v -> if (i % 2 == 0) say(v) else say(v, REVERB) }
        assertEquals("the model stays loaded", 1, loads)
        assertFalse(engine.voices().any { it.id !in ids })
    }

    /** Hot phone: every Turbo voice needs a Nano speaker, for every sentence. */
    @Test
    fun aStandInIsFoundOnce() {
        installAllPacks()
        install("piper-vi")
        val turbo = engine.voices().filter { it.engine == "vizipvoice" }
        fun round(): Double {
            val start = System.nanoTime()
            turbo.forEach { assertNotNull(engine.voiceFor(it, Tier.PIPER, adaptive = true)) }
            return (System.nanoTime() - start) / 1e6 / turbo.size
        }
        val first = round()
        val then = round()
        println("a Nano speaker for a Turbo voice: first %.4f ms, then %.4f ms".format(first, then))
        assertTrue(then < 0.1)
    }
}
