package com.vinext.voice

import android.content.Context
import com.vinext.voice.EngineCatalog.NANO
import com.vinext.voice.g2p.G2p
import com.vinext.voice.g2p.SyllableTableG2p
import com.vinext.voice.synth.NanoSynthesizer
import com.vinext.voice.synth.NanoSynthesizer.Quality
import com.vinext.voice.synth.NanoVoice
import com.vinext.voice.synth.NanoVoices
import com.vinext.voice.synth.Pcm
import com.vinext.voice.synth.VoiceDsp
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow
import kotlin.math.roundToInt

/** A voice this build can really speak with. */
class SpeechVoice(val entry: RegistryVoice, val preset: NanoVoice, val dsp: VoiceDsp) {
    val id: String get() = entry.id
}

/** Where rendered audio goes. Both calls return false to stop the speech. */
interface SpeechSink {
    fun start(sampleRate: Int): Boolean

    /** 16-bit mono PCM; may block while the player is full. */
    fun write(pcm: ByteArray): Boolean
}

/**
 * Text to audio: SpeechPlan -> G2P -> VieNeu Nano -> VoiceDsp -> PCM.
 *
 * One instance per process ([get]), shared by the TTS service and the control
 * panel, so that a model downloaded in the panel is at once usable by the
 * service and is loaded into memory only once.
 */
class SpeechEngine(
    val registry: VoiceRegistry,
    private val pronunciation: Pronunciation,
    private val g2p: G2p,
    private val presets: NanoVoices,
    val store: ModelStore,
    private val cache: LruArtifactCache,
    private val loadModel: (File) -> NanoSynthesizer,
) {
    enum class Outcome { DONE, STOPPED, MODEL_MISSING }

    /** One thread: ONNX Runtime already spreads each chunk over the cores. */
    private val renderer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vinext-render").apply { isDaemon = true }
    }
    private val downloader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vinext-download").apply { isDaemon = true }
    }
    private val downloadErrors = ConcurrentHashMap<String, String>()
    private val pendingDownloads: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private val packVoices = ConcurrentHashMap<String, List<SpeechVoice>>()
    private val modelLock = Any()

    /** Consecutive chunks that took longer to render than to play. */
    @Volatile
    private var slowChunks = 0

    // --------------------------------------------------------------- voices

    private val presetVoices: List<SpeechVoice> = registry.voices
        .filter { it.engine == NANO }
        .mapNotNull { v -> presets[v.voice]?.let { SpeechVoice(v, it, VoiceDsp()) } }

    val defaultVoice: SpeechVoice =
        presetVoices.firstOrNull { it.preset.name == DEFAULT_PRESET } ?: presetVoices.first()

    fun modelReady(): Boolean = store.state(NANO).let {
        it == ModelStore.State.READY || it == ModelStore.State.IN_USE
    }

    /** The preset voices, then the Nano voices of every downloaded pack. */
    fun voices(): List<SpeechVoice> =
        presetVoices + EngineCatalog.PACKS.keys.flatMap(::voicesOfPack)

    fun voicesOfPack(packId: String): List<SpeechVoice> {
        if (store.state(packId) != ModelStore.State.READY) return emptyList()
        return packVoices.getOrPut(packId) {
            try {
                parsePack(File(store.dirFor(packId), "$packId.json").readText())
            } catch (e: Exception) {
                emptyList() // a broken pack must not take the other voices down
            }
        }
    }

    private fun parsePack(json: String): List<SpeechVoice> {
        val seeds = JSONObject(json).getJSONArray("voices")
        return (0 until seeds.length()).map { seeds.getJSONObject(it) }
            .filter { it.optString("engine") == NANO }
            .mapNotNull { seed ->
                val base = seed.getString("base_voice")
                presets[base]?.let {
                    SpeechVoice(
                        RegistryVoice.fromJson(seed).copy(voice = base),
                        it,
                        VoiceDsp.fromSeed(seed.getJSONObject("dsp")),
                    )
                }
            }
    }

    /**
     * The voice for a request. A registry voice of an engine that cannot run
     * here (Turbo) maps to the most similar Nano one. Null: not our language.
     */
    fun resolve(name: String?, lang: String): SpeechVoice? {
        voices().firstOrNull { it.id == name }?.let { return it }
        val wanted = name?.let(registry::byId)
        if (!Router.langMatches("vi", wanted?.lang ?: lang.ifEmpty { "vi" })) return null
        if (wanted == null) return defaultVoice
        val id = Router.pickVoice(
            registry.jsonForRouting(), "vi", gender = wanted.gender,
            region = wanted.region, style = wanted.style, age = wanted.age, engine = NANO,
        ).getString("id")
        return presetVoices.firstOrNull { it.id == id } ?: defaultVoice
    }

    // --------------------------------------------------------------- speech

    /**
     * Speak [text]; blocks until everything was handed to [sink]. The next
     * chunks render while [sink] is still playing the current one.
     *
     * [rate] and [pitch] are factors, 1.0 = normal. In [adaptive] mode a phone
     * that cannot keep up at [quality] switches to [Quality.FAST].
     */
    fun speak(
        text: String,
        voice: SpeechVoice,
        sink: SpeechSink,
        rate: Double = 1.0,
        pitch: Double = 1.0,
        quality: Quality = Quality.HIGH,
        adaptive: Boolean = true,
        stopped: () -> Boolean = { false },
    ): Outcome {
        val plan = SpeechPlan.of(text, pronunciation)
        if (plan.isEmpty()) return Outcome.DONE
        if (!store.acquire(NANO)) return Outcome.MODEL_MISSING

        // Pitch = play the samples faster. The model is asked for speech that
        // is slower by the same factor, so the tempo stays right.
        val shift = (pitch * 2.0.pow(voice.dsp.pitchSemitones / 12)).coerceIn(0.5, 2.0)
        val sampleRate = (NanoSynthesizer.SAMPLE_RATE * shift).roundToInt()
        val speed = (rate * voice.dsp.speed).coerceIn(0.25, 4.0) / shift
        val abort = AtomicBoolean(false)
        val job = Job(voice, speed, sampleRate, quality, adaptive) { abort.get() || stopped() }
        val queue = ArrayDeque<Future<ByteArray?>>()
        try {
            if (!sink.start(sampleRate)) return Outcome.STOPPED
            var next = 0
            for (i in plan.indices) {
                while (next < plan.size && next <= i + LOOKAHEAD) {
                    val chunk = plan[next++].text
                    queue.addLast(
                        renderer.submit(Callable { synchronized(job) { render(chunk, job) } }),
                    )
                }
                val pcm = await(queue.removeFirst()) ?: return Outcome.STOPPED
                if (!sink.write(pcm)) return Outcome.STOPPED
                val gap = if (i == plan.lastIndex) TAIL_S else plan[i].gapAfter.seconds
                if (!sink.write(silence(gap, sampleRate))) return Outcome.STOPPED
            }
            return Outcome.DONE
        } finally {
            // Queued jobs now return at once. The model may be closed as soon as
            // it is released, so wait for the one that is still running.
            abort.set(true)
            synchronized(job) {}
            store.release(NANO)
        }
    }

    private class Job(
        val voice: SpeechVoice,
        val speed: Double,
        val sampleRate: Int,
        val quality: Quality,
        val adaptive: Boolean,
        val cancelled: () -> Boolean,
    )

    private fun await(future: Future<ByteArray?>): ByteArray? = try {
        future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private fun render(text: String, job: Job): ByteArray? {
        if (job.cancelled()) return null
        val quality = if (job.adaptive && slowChunks >= 2) Quality.FAST else job.quality
        val voice = job.voice
        val key = listOf(voice.id, voice.dsp, job.speed, job.sampleRate, quality, text)
            .joinToString("|")
        cache.get(key)?.let { return it }

        val model = model()
        val startedAt = System.nanoTime()
        val wav = model.synthesize(
            g2p.convert(text), voice.preset, job.speed, quality, job.cancelled,
        ) ?: return null
        val tookSeconds = (System.nanoTime() - startedAt) / 1e9
        if (quality == Quality.HIGH) {
            val slow = tookSeconds * job.sampleRate > wav.size * 0.9
            slowChunks = if (slow) slowChunks + 1 else 0
        }
        val pcm = Pcm.toPcm16(voice.dsp.colour(wav, job.sampleRate))
        try {
            cache.put(key, pcm)
        } catch (e: IOException) {
            // Storage full: speaking matters more than caching.
        }
        return pcm
    }

    private fun silence(seconds: Double, sampleRate: Int): ByteArray {
        // Every clip already keeps a little silence at both of its edges.
        val s = (seconds - 2 * Pcm.EDGE_KEEP_S).coerceAtLeast(0.0)
        return ByteArray((s * sampleRate).toInt() * 2)
    }

    private fun model(): NanoSynthesizer = synchronized(modelLock) {
        (store.lruGet(NANO) as? NanoSynthesizer)
            ?: loadModel(store.dirFor(NANO)).also { store.touch(NANO, it) { it.close() } }
    }

    /** Free the model's memory unless it is speaking; it reloads on demand. */
    fun unloadIfIdle() = synchronized(modelLock) {
        if (store.state(NANO) != ModelStore.State.IN_USE) store.evict(NANO)
    }

    // ------------------------------------------------------------ downloads

    /**
     * Download an engine or a voice pack in the background. The UI follows
     * [ModelStore.state], [ModelStore.progress] and [downloadError].
     */
    fun download(id: String) {
        downloadErrors.remove(id)
        pendingDownloads.add(id)
        downloader.execute {
            try {
                val spec = if (id in EngineCatalog.PACKS) {
                    EngineCatalog.packSpec(id)
                } else {
                    EngineCatalog.engineSpec(id, registry.enginesLicense(id).orEmpty())
                }
                store.register(spec)
                store.download(id)
            } catch (e: Exception) {
                downloadErrors[id] = e.message ?: e.javaClass.simpleName
            } finally {
                pendingDownloads.remove(id)
            }
        }
    }

    fun downloading(id: String): Boolean = id in pendingDownloads

    fun downloadError(id: String): String? = downloadErrors[id]

    companion object {
        /** The SDK's default Nano voice. */
        private const val DEFAULT_PRESET = "Minh Quân"

        /** Chunks rendered ahead of the one that is playing. */
        private const val LOOKAHEAD = 2

        /** Readers send one sentence per request; keep them apart. */
        private const val TAIL_S = 0.35

        private const val CACHE_BYTES = 64L * 1024 * 1024 // ~22 minutes

        @Volatile
        private var instance: SpeechEngine? = null

        fun get(context: Context): SpeechEngine = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context) = SpeechEngine(
            registry = VoiceRegistry.fromAssets(context),
            pronunciation = Pronunciation.fromAssets(context),
            g2p = SyllableTableG2p.fromAssets(context),
            presets = context.assets.open("voices/nano_voices.bin").use {
                NanoVoices.parse(it.readBytes())
            },
            store = ModelStore(File(context.filesDir, "models")),
            cache = LruArtifactCache(File(context.cacheDir, "speech"), CACHE_BYTES),
            loadModel = { dir ->
                // Half the cores: on phones that is about the fast half.
                val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
                NanoSynthesizer.load(dir, threads)
            },
        )
    }
}
