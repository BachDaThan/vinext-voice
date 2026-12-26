package com.vinext.voice

import android.content.Context
import android.os.Process
import android.util.Log
import com.vinext.voice.BatteryPolicy.Tier
import com.vinext.voice.EngineCatalog.KOKORO
import com.vinext.voice.EngineCatalog.PIPER
import com.vinext.voice.EngineCatalog.VIZIPVOICE
import com.vinext.voice.g2p.IntlG2p
import com.vinext.voice.g2p.SyllableTableG2p
import com.vinext.voice.synth.CharTokenizer
import com.vinext.voice.synth.CloneStore
import com.vinext.voice.synth.KokoroSynthesizer
import com.vinext.voice.synth.OrtPiperSynthesizer
import com.vinext.voice.synth.OrtZipVoiceSynthesizer
import com.vinext.voice.synth.Pcm
import com.vinext.voice.synth.StreamingVoiceFx
import com.vinext.voice.synth.VoiceDsp
import com.vinext.voice.synth.ZipVoiceVoices
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** A preset voice, or one of a voice pack: a preset with its own colour. */
class SpeechVoice(val entry: RegistryVoice, val dsp: VoiceDsp) {
    val id: String get() = entry.id
    val engine: String get() = entry.engine
    val platformName: String get() = entry.platformName
}

/** A bounded view of a PCM buffer. [length] is in bytes, not samples. */
class PcmSlice(
    val data: ByteArray,
    val offset: Int = 0,
    val length: Int = data.size,
) {
    init {
        require(offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset) {
            "PCM slice is outside its buffer"
        }
    }
}

/** Where rendered audio goes. Write calls return false to stop the speech. */
interface SpeechSink {
    fun start(sampleRate: Int): Boolean

    /** 16-bit mono PCM; may block while the player is full. */
    fun write(pcm: ByteArray): Boolean

    /**
     * Write a slice without requiring the sink to own or retain its array.
     * Existing sinks can keep implementing [write(ByteArray)]; the default
     * method makes a temporary exact-length copy for compatibility.
     */
    fun write(pcm: PcmSlice): Boolean =
        // A legacy sink may retain the array. Never give it a pooled array,
        // even when the requested slice happens to cover the whole buffer.
        write(pcm.data.copyOfRange(pcm.offset, pcm.offset + pcm.length))
}

/**
 * Text to audio: SpeechPlan / IntlPlan -> [SpeechModel] -> VoiceDsp -> PCM.
 *
 * Vietnamese is read by ViZipVoice or Piper-Vi, whichever the caller's
 * [Tier] asks for and the user has downloaded; other languages by Kokoro.
 *
 * One instance per process ([get]), shared by the TTS service and the control
 * panel, so that a model downloaded in the panel is at once usable by the
 * service and is loaded into memory only once.
 */
class SpeechEngine(
    val registry: VoiceRegistry,
    private val pronunciation: Pronunciation,
    val store: ModelStore,
    private val cache: LruArtifactCache,
    private val idleMillis: Long = IDLE_MILLIS,
    private val packBase: String = EngineCatalog.RAW_BASE,
    /** Current device policy; production reads battery/heat for every load. */
    private val threadCount: () -> Int = { 2 },
    /** Thermal pacing for BACKGROUND renders (prefetch only): milliseconds
     *  to wait before each chunk so a hot phone cools while the current
     *  utterance is still playing. Live speech never waits (0). */
    private val chunkCooldownMs: () -> Int = { 0 },
    /** Monotonic clock, injectable so TTFA tests do not depend on wall time. */
    private val clock: () -> Long = { System.nanoTime() },
    /** Called on the render thread before [load] and every chunk. */
    private val prioritize: (engineId: String) -> Unit = {},
    /** Optional thread-aware loader; the two-argument loader remains the
     *  default for tests and embedders. */
    private val loadWithThreads: ((engineId: String, dir: File, threads: Int) -> SpeechModel)? = null,
    /** Phase diagnostics are installed by the Android factory; tests stay headless. */
    private val diagnostics: (String) -> Unit = {},
    private val load: (engineId: String, dir: File) -> SpeechModel =
        { engineId, _ -> error("no model loader for $engineId") },
) {
    enum class Outcome { DONE, STOPPED, MODEL_MISSING }

    /** One thread: ONNX Runtime already spreads each chunk over the cores. */
    private val renderer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vinext-render").apply { isDaemon = true }
    }
    private val downloader = Executors.newFixedThreadPool(PARALLEL_DOWNLOADS) { r ->
        Thread(r, "vinext-download").apply { isDaemon = true }
    }
    /** Threads on demand: a removal waits for the speech that uses the files. */
    private val background = Executors.newCachedThreadPool { r ->
        Thread(r, "vinext-background").apply { isDaemon = true }
    }
    private val cleaner = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vinext-idle").apply { isDaemon = true }
    }
    private val downloadErrors = ConcurrentHashMap<String, String>()
    private val pendingDownloads: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private val modelLock = Any()
    /** Guarded by [modelLock]. A session's ORT thread pool cannot be changed
     *  after creation, so remember why it was loaded. */
    private val loadedThreads = HashMap<String, Int>()
    /** Number of renders using each loaded session; never close one of these. */
    private val renderingModels = HashMap<String, Int>()
    private val activeJobs: MutableSet<Job> = Collections.newSetFromMap(ConcurrentHashMap())
    private val pinnedEngines: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    // Cross-utterance prefetch (Hạng mục 1.1): at most 2 rendered utterances
    // wait here so the next QUEUE_ADD sentence starts playing instantly.
    // A generation token cancels in-flight prefetches on stop/flush.
    private class Prefetched(val sampleRate: Int, val engineId: String, val pcm: ByteArray)
    private val prefetchLock = Any()
    private val prefetched = LinkedHashMap<String, Prefetched>()
    private val prefetchPending = HashSet<String>()
    private val prefetchGeneration = AtomicLong(0)
    private val prefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vinext-prefetch").apply { isDaemon = true }
    }

    /** Stateful across utterances so a character keeps its voice all book. */
    private val narrativeRouter = NarrativeRouter()

    /** At most one preview engine is retained by the visible control panel.
     *  The owner token makes an old Activity unable to release a newer one. */
    private val previewLock = Any()
    private var previewOwner: Any? = null
    private var previewEngine: String? = null

    /** PCM handed to a sink is borrowed only for the synchronous write. */
    private val pcmBuffers = BoundedBufferPool<ByteArray>(
        create = { ByteArray(it) },
        capacity = { it.size },
        maxBuffers = 8,
        maxBytes = 8L * 1024 * 1024,
        maxBufferBytes = 1024 * 1024,
    )

    @Volatile
    private var lastTtfaNanos: Long? = null
    private val ttfaGeneration = AtomicLong(0)
    private val warmUpGeneration = AtomicLong(0)

    /** Milliseconds from the start of the latest request to its first
     *  successful PCM hand-off. Cleared when a new request starts; null until
     *  that request has produced audio. */
    fun lastTtfaMillis(): Long? = lastTtfaNanos?.let { (it / 1_000_000).coerceAtLeast(0) }

    private fun diagnostic(message: String) = diagnostics(message)

    /** Per engine: consecutive chunks that took longer to render than to play. */
    private val slowChunks = ConcurrentHashMap<String, Int>()

    private fun tooSlow(engineId: String) = (slowChunks[engineId] ?: 0) >= 2

    // --------------------------------------------------------------- voices

    private val presetVoices: List<SpeechVoice> = registry.voices
        .filter { it.engine in EngineCatalog.ENGINES }
        .map { SpeechVoice(it, VoiceDsp()) }

    /** The registry's Vietnamese voice. */
    val defaultVoice: SpeechVoice = checkNotNull(presetFor("vi"))

    private fun presetFor(lang: String, like: RegistryVoice? = null, engine: String? = null): SpeechVoice? {
        val default = registry.defaults()[Router.fold(lang).substringBefore('-')]
        val picked = try {
            Router.pickVoice(
                registry.jsonForRouting(), lang, like?.gender, like?.region, like?.style, like?.age,
                engine, prefer = if (like == null) listOfNotNull(default) else emptyList(),
            ).getString("id")
        } catch (_: LookupError) {
            return null
        }
        return presetVoices.firstOrNull { it.id == picked }
    }

    /** Base output rate of an engine (before pitch shift), for tone refs. */
    fun baseSampleRate(engineId: String): Int = SAMPLE_RATES[engineId] ?: 24_000

    fun ready(engineId: String): Boolean = store.state(engineId).let {
        it == ModelStore.State.READY || it == ModelStore.State.IN_USE
    }

    /** Whether [voice] can speak now, if need be through the other VieNeu. */
    fun canSpeak(voice: SpeechVoice): Boolean =
        if (voice.engine == KOKORO) ready(KOKORO) else ready(VIZIPVOICE) || ready(PIPER)

    /** All voices at one [ModelStore.version]. */
    private class Voices(val version: Long, packs: Map<String, List<SpeechVoice>>, presets: List<SpeechVoice>) {
        val all: List<SpeechVoice> = presets + packs.values.flatten()
        val byId: Map<String, SpeechVoice> = all.associateBy { it.id }
        val byPlatformName: Map<String, SpeechVoice> = all.associateBy { it.platformName }
        val packOf: Map<String, String> =
            packs.flatMap { (pack, voices) -> voices.map { it.id to pack } }.toMap()
        val packSizes: Map<String, Int> = packs.mapValues { it.value.size }
    }

    @Volatile
    private var known: Voices? = null
    private val knownLock = Any()

    /** Reads the packs again only after one came or went. */
    private fun known(): Voices {
        known?.takeIf { it.version == store.version }?.let { return it }
        return synchronized(knownLock) {
            // Taken first: a change while reading makes the result out of date.
            val version = store.version
            known?.takeIf { it.version == version }
                ?: Voices(version, registry.packs.associate { it.id to voicesOfPack(it.id) }, presetVoices)
                    .also { known = it }
        }
    }

    /** Pin an engine for as long as the system TTS service needs it. Pinning
     *  does not load a missing model; an already downloaded model is warmed
     *  by [warmUp], and the first synthesis loads it on demand otherwise. */
    fun pin(engineId: String) {
        if (engineId in EngineCatalog.ENGINES) pinnedEngines += engineId
    }

    /** Release a pin; the normal idle policy can unload the engine again. */
    fun unpin(engineId: String) {
        if (pinnedEngines.remove(engineId)) warmUpGeneration.incrementAndGet()
    }

    /**
     * Retain only the engine used by the visible preview until the returned
     * lease is closed. This does not load or warm a missing model, and it is
     * independent of the service's pins. The owner token prevents an old
     * Activity from releasing a newer Activity's lease.
     */
    fun retainPreview(engineId: String): AutoCloseable {
        if (engineId !in EngineCatalog.ENGINES) return AutoCloseable { }
        val owner = Any()
        val previous = synchronized(previewLock) {
            val old = previewEngine
            previewOwner = owner
            previewEngine = engineId
            old
        }
        if (previous != null && previous != engineId) releasePreviewModel(previous)
        return AutoCloseable {
            val released = synchronized(previewLock) {
                if (previewOwner === owner) {
                    previewOwner = null
                    previewEngine = null
                    true
                } else false
            }
            if (released) {
                // Let the normal idle policy close it after active requests
                // drain; an immediate background eviction can race a reload.
                restartIdleTimer(idleMillis)
            }
        }
    }

    /** Close an old preview model off the UI thread, never one still leased. */
    private fun releasePreviewModel(engineId: String) {
        background.execute {
            synchronized(modelLock) {
                if (!isResident(engineId)) unload(engineId)
            }
        }
    }

    private fun isResident(engineId: String): Boolean =
        engineId in pinnedEngines || synchronized(previewLock) { previewEngine == engineId }

    /**
     * Read the packs now, so that the first request finds every voice in the
     * hash map already. Later ones come from there too: changing the character
     * between two sentences is one lookup. A pinned, downloaded engine is
     * warmed too, avoiding its first-load latency on the first utterance.
     */
    fun warmUp() {
        val generation = warmUpGeneration.incrementAndGet()
        background.execute {
            known()
            pinnedEngines.toList().forEach { id ->
                if (generation != warmUpGeneration.get() || id !in pinnedEngines || !ready(id)) {
                    return@forEach
                }
                // Use the same renderer as real chunks. A warm-up must never
                // race another inference on a session or delay a new request
                // behind a second renderer.
                renderer.execute { warmUpOnRenderer(id, generation) }
            }
        }
    }

    private fun warmUpNeeded(engineId: String, generation: Long) =
        generation == warmUpGeneration.get() && engineId in pinnedEngines && speakers.get() == 0

    /** Run a tiny, silent inference after the pinned model has loaded. */
    private fun warmUpOnRenderer(engineId: String, generation: Long) {
        if (!warmUpNeeded(engineId, generation) || !store.acquire(engineId)) return
        var releaseModel: (() -> Unit)? = null
        try {
            if (!warmUpNeeded(engineId, generation)) return
            // The fast engine has no preset voices: warm its one speaker.
            val voice = presetVoices.firstOrNull { it.engine == engineId }
                ?: registry.soloVoice(engineId)?.let { SpeechVoice(it, VoiceDsp()) }
                ?: return
            prioritize(engineId)
            val (model, release) = renderingModel(engineId, threadCount())
            releaseModel = release
            if (!warmUpNeeded(engineId, generation)) return
            val request = SpeechModel.Request(
                text = if (engineId == KOKORO) "Hello." else "Xin chào các bạn.",
                voice = voice.entry,
                tempo = 1.0,
                light = true,
                cancelled = { !warmUpNeeded(engineId, generation) },
            )
            // Deliberately discard every emitted array: this warms ORT and
            // its tensor input pools without creating an audible utterance or
            // a disk-cache entry.
            model.render(request) { }
        } catch (_: Exception) {
            // A broken/missing model is reported by the next real speak().
        } finally {
            releaseModel?.invoke()
            store.release(engineId)
            restartIdleTimer(idleMillis)
        }
    }

    /** The preset voices, then those of every downloaded pack. */
    fun voices(): List<SpeechVoice> = known().all

    fun voice(id: String?): SpeechVoice? = known().let {
        // Old ids remain valid for clients which cached them before the
        // Android-visible, descriptive name was introduced.
        it.byId[id] ?: it.byPlatformName[id]
    } ?: soloSpeech(id)

    /** `piper-vi:<speaker>` from a pin or pack still names the one fast speaker. */
    private fun soloSpeech(id: String?): SpeechVoice? {
        if (id == null || !id.contains(':')) return null
        val engine = id.substringBefore(':').takeIf { it.isNotEmpty() } ?: return null
        val solo = registry.soloVoice(engine) ?: return null
        return SpeechVoice(solo, VoiceDsp())
    }

    /** The pack a voice came with, null for a preset voice. */
    fun packOf(voice: SpeechVoice): RegistryPack? =
        known().packOf[voice.id]?.let { id -> registry.packs.first { it.id == id } }

    /** A pack downloaded by an older app, with other voices than today's. */
    fun outdated(pack: RegistryPack): Boolean =
        ready(pack.id) && known().packSizes[pack.id] != pack.count

    private fun voicesOfPack(packId: String): List<SpeechVoice> {
        if (!ready(packId)) return emptyList()
        return try {
            parsePack(File(store.dirFor(packId), "$packId.json").readText())
        } catch (e: Exception) {
            emptyList() // a broken pack must not take the other voices down
        }
    }

    private fun parsePack(json: String): List<SpeechVoice> {
        val seeds = JSONObject(json).getJSONArray("voices")
        return (0 until seeds.length()).map { seeds.getJSONObject(it) }.mapNotNull { seed ->
            val engine = seed.optString("engine")
            // A catalogue-less fast engine has one speaker, so a seed that
            // names any base voice of it still renders.
            val base = registry.byId("$engine:${seed.getString("base_voice")}")
                ?: registry.soloVoice(engine)
                ?: return@mapNotNull null
            SpeechVoice(
                RegistryVoice.fromJson(seed).copy(voice = base.voice, region = base.region),
                VoiceDsp.fromSeed(seed.getJSONObject("dsp")),
            )
        }
    }

    /** The named voice, else the best one for [lang]. Null: not our language. */
    fun resolve(name: String?, lang: String): SpeechVoice? =
        voice(name)
            ?: if (lang.isEmpty() || Router.langMatches("vi", lang)) defaultVoice else presetFor(lang)

    /** What will really speak: [voice] itself or a similar one, or null. */
    fun voiceFor(voice: SpeechVoice, tier: Tier, adaptive: Boolean): SpeechVoice? {
        if (voice.engine == KOKORO) return voice.takeIf { ready(KOKORO) }
        val saving = tier == Tier.PIPER || (adaptive && tooSlow(VIZIPVOICE))
        val wanted = if (voice.engine == VIZIPVOICE && saving) PIPER else voice.engine
        val engine = listOf(wanted, PIPER, VIZIPVOICE).firstOrNull(::ready) ?: return null
        if (engine == voice.engine) return voice
        val stand = standIns[engine to voice.entry]
            ?: standIn(voice.entry, engine)?.also { standIns[engine to voice.entry] = it }
            ?: return null
        // Never hand back a voice of a third engine: speak() acquires by engine.
        if (stand.engine != engine) return null
        return SpeechVoice(stand, voice.dsp)
    }

    /** Finding one goes through the whole registry, and a hot phone needs one per sentence. */
    private val standIns = ConcurrentHashMap<Pair<String, RegistryVoice>, RegistryVoice>()

    /** The same speaker when both engines have him, else someone alike. */
    private fun standIn(voice: RegistryVoice, engine: String): RegistryVoice? =
        (presetVoices.firstOrNull { it.engine == engine && it.entry.voice == voice.voice }
            // The router may answer with a voice of another engine: keep the
            // stand-in on [engine] or speak() cannot acquire it.
            ?: presetFor("vi", like = voice, engine = engine)?.takeIf { it.engine == engine })
            ?.entry
            ?: registry.soloVoice(engine)

    // --------------------------------------------------------------- speech

    private class Chunk(val text: String, var gapAfter: Double, val voice: SpeechVoice)

    private fun basePlan(text: String, voice: SpeechVoice): List<Chunk> {
        // Long reader chapters: let the native SDK slice the input into
        // <=120-codepoint pieces first (one bounded pass instead of huge
        // regex intermediates), then run each slice through the normal
        // pipeline. Discarded when any slice still carries ASCII digits --
        // the native normalizer is a subset of ViNormalizer (host-verified
        // weaker on grouped numbers), so digit-bearing slices mean the
        // Kotlin whole-text path must handle it instead.
        if (text.length > LONG_TEXT_CHARS) {
            val slices = NativeVoiceCore.normalizeChunks(text)
            if (slices != null && slices.none { slice -> slice.any { it in '0'..'9' } }) {
                val out = ArrayList<Chunk>()
                for (slice in slices) out += basePlanRaw(slice, voice)
                if (out.isNotEmpty()) {
                    for (i in out.indices) if (i < out.lastIndex && out[i].gapAfter < GAP_MINOR) out[i].gapAfter = GAP_MINOR
                    return out
                }
            }
        }
        return basePlanRaw(text, voice)
    }

    private fun basePlanRaw(text: String, voice: SpeechVoice): List<Chunk> {
        val chunks = if (voice.engine == KOKORO) {
            IntlPlan.of(text).map { Chunk(it.text, it.gapAfter.seconds, voice) }
        } else {
            SpeechPlan.of(text, pronunciation).map { Chunk(it.text, it.gapAfter.seconds, voice) }
        }
        return if (voice.engine == PIPER) splitFirstPiece(chunks) else chunks
    }

    /**
     * Piper-Vi renders a whole chunk before its first sample can play, so a
     * full 140-char first chunk costs seconds of silence on a slow phone
     * (field log, Galaxy A71: firstPieceMs 3–7 s, TTFA up to 21 s,
     * AudioTrack underruns between reader sentences). When the first
     * chunk is long, cut a short lead piece at the latest clause
     * boundary in the 35–65 char window; a comma-free sentence is cut
     * at the word boundary nearest 45 chars instead (40–55 window), so
     * the lead piece is ALWAYS short. It speaks almost immediately
     * while the rest of the sentence keeps rendering behind it. Only
     * the FIRST chunk of the plan is shortened — later chunks render
     * during playback and are not on the TTFA path. ViZipVoice/Kokoro emit
     * pieces while synthesizing and do not need this.
     */
    private fun splitFirstPiece(chunks: List<Chunk>): List<Chunk> {
        val first = chunks.firstOrNull() ?: return chunks
        if (first.text.length <= FIRST_PIECE_MAX_CHARS) return chunks
        val at = firstPieceBoundary(first.text) ?: return chunks
        val head = first.text.substring(0, at).trimEnd()
        val tail = first.text.substring(at).trimStart()
        if (head.length < FIRST_PIECE_MIN_CHARS || tail.isEmpty()) return chunks
        val lead = Chunk(head, GAP_MINOR, first.voice)
        val rest = Chunk(tail, first.gapAfter, first.voice)
        return listOf(lead, rest) + chunks.drop(1)
    }

    /**
     * Cut point for the lead piece, as an index into [text] (head is
     * `text[0, cut)`, tail starts at `text[cut)`):
     *  1. latest clause punctuation with the head in
     *     [FIRST_PIECE_MIN_CHARS]..[FIRST_PIECE_MAX_CHARS] (35..65);
     *  2. otherwise the word boundary (space) nearest
     *     [FIRST_PIECE_WORD_TARGET] within [FIRST_PIECE_WORD_MIN]..
     *     [FIRST_PIECE_WORD_MAX] (40..55) — a long comma-free sentence
     *     must not keep the whole chunk: field log showed firstPieceMs
     *     climbing back to 16–21 s for those;
     *  3. otherwise (one token longer than the window) a hard cut at
     *     [FIRST_PIECE_WORD_MAX] rather than silence.
     */
    private fun firstPieceBoundary(text: String): Int? {
        val from = minOf(FIRST_PIECE_MAX_CHARS, text.length)
        for (i in from downTo FIRST_PIECE_MIN_CHARS) {
            val c = text[i - 1]
            val boundary = c == ',' || c == ';' || c == ':' || c == '—' || c == '–' || c == '…' ||
                (c == '.' && (i == text.length || text[i] == ' '))
            if (boundary) return i
        }
        var best: Int? = null
        var bestDist = Int.MAX_VALUE
        val to = minOf(FIRST_PIECE_WORD_MAX, text.length - 1)
        for (j in FIRST_PIECE_WORD_MIN..to) {
            if (text[j] == ' ') {
                val dist = kotlin.math.abs(j - FIRST_PIECE_WORD_TARGET)
                if (dist < bestDist) {
                    bestDist = dist
                    best = j
                }
            }
        }
        if (best != null) return best
        return if (text.length > FIRST_PIECE_WORD_MAX) FIRST_PIECE_WORD_MAX else null
    }

    /**
     * Chunks for one utterance. With [autoCast] the passage is split into
     * narration/dialogue/thought/system segments first and each segment is
     * planned with its own voice (same engine+language pool, so the sink's
     * sample rate never changes mid-utterance).
     */
    private fun plan(text: String, voice: SpeechVoice, autoCast: Boolean): List<Chunk> {
        if (!autoCast) return basePlan(text, voice)
        val segments = synchronized(narrativeRouter) { AutoCast.segment(text, narrativeRouter) }
        if (segments.size <= 1) return basePlan(text, voice)
        val candidates = voices()
        val out = ArrayList<Chunk>()
        for ((index, segment) in segments.withIndex()) {
            val segVoice = AutoCast.voiceFor(segment, voice, candidates) { packOf(it) }
            val chunks = basePlan(segment.text, segVoice)
            if (chunks.isEmpty()) continue
            if (index < segments.lastIndex) {
                chunks[chunks.lastIndex].gapAfter = maxOf(chunks[chunks.lastIndex].gapAfter, GAP_SENTENCE)
            }
            out += chunks
        }
        return out.ifEmpty { basePlan(text, voice) }
    }

    /**
     * Speak [text]; blocks until everything was handed to [sink]. The next
     * chunks render while [sink] is still playing the current one.
     *
     * [rate] and [pitch] are factors, 1.0 = normal. [tier] selects ViZipVoice
     * or Piper-Vi for the Vietnamese voices. In [adaptive] mode a phone that cannot keep
     * up uses a lighter way next time.
     */
    fun speak(
        text: String,
        requested: SpeechVoice,
        sink: SpeechSink,
        rate: Double = 1.0,
        pitch: Double = 1.0,
        tier: Tier = Tier.VIZIPVOICE,
        adaptive: Boolean = true,
        /** Called with the engine actually selected after fallback policy. */
        onEngineSelected: (String) -> Unit = {},
        stopped: () -> Boolean = { false },
        /** Split narration/dialogue/thought/system onto different voices. */
        autoCast: Boolean = false,
        /** Anime tone-color reference (PCM16 at the engine rate), or null. */
        toneColorRefPcm: ByteArray? = null,
    ): Outcome {
        // Cross-utterance prefetched audio replays without touching a model.
        val key = prefetchKey(text, requested, rate, pitch, tier, adaptive, autoCast, toneColorRefPcm != null)
        val hit = synchronized(prefetchLock) { prefetched.remove(key) }
        if (hit != null) return replay(hit, sink, onEngineSelected, stopped)
        return speakRendered(
            text, requested, sink, rate, pitch, tier, adaptive,
            onEngineSelected, stopped, autoCast, toneColorRefPcm, cooldownMs = { 0 },
        )
    }

    private fun speakRendered(
        text: String,
        requested: SpeechVoice,
        sink: SpeechSink,
        rate: Double,
        pitch: Double,
        tier: Tier,
        adaptive: Boolean,
        onEngineSelected: (String) -> Unit,
        stopped: () -> Boolean,
        autoCast: Boolean,
        toneColorRefPcm: ByteArray?,
        cooldownMs: () -> Int,
    ): Outcome {
        val requestId = ttfaGeneration.incrementAndGet()
        val requestedAt = clock()
        lastTtfaNanos = null
        diagnostic("request $requestId start engine=${requested.engine}")
        if (stopped()) return Outcome.STOPPED
        var plan = plan(text, requested, autoCast)
        if (plan.isEmpty()) return Outcome.DONE
        var voice: SpeechVoice
        var attempt = 0
        while (true) {
            // Asking again lets the other engine answer when the first was
            // removed mid-flight - but never in a busy loop. `speak()` on a
            // voice whose engine is not installed used to spin here forever
            // (CI saw only a test timeout); it now says MODEL_MISSING at once.
            voice = voiceFor(requested, tier, adaptive) ?: return Outcome.MODEL_MISSING
            if (store.acquire(voice.engine)) break
            if (++attempt >= 3) return Outcome.MODEL_MISSING
            Thread.yield()
        }
        if (autoCast && voice.id != requested.id) {
            // Engine fell back (ViZipVoice->Piper-Vi stand-in): segment voices belong
            // to the requested engine's pool, so re-plan plainly with the
            // voice that will actually speak. Correctness over casting.
            plan = basePlan(text, voice)
            if (plan.isEmpty()) {
                store.release(voice.engine)
                return Outcome.DONE
            }
        }
        if (!(autoCast && voice.id == requested.id)) {
            // Plain speech: every chunk is spoken by the post-fallback voice
            // (plan() ran with the requested one, which may be another
            // engine entirely). Auto-cast keeps its per-segment voices.
            plan = plan.map { Chunk(it.text, it.gapAfter, voice) }
        }
        diagnostic("request $requestId voice=${voice.engine} tier=$tier adaptive=$adaptive")
        speakers.incrementAndGet()

        // Pitch = play the samples faster. The model is asked for speech that
        // is slower by the same factor, so the tempo stays right.
        val shift = (pitch * 2.0.pow(voice.dsp.pitchSemitones / 12)).coerceIn(0.5, 2.0)
        val sampleRate = (SAMPLE_RATES.getValue(voice.engine) * shift).roundToInt()
        val tempo = (rate * voice.dsp.speed).coerceIn(0.25, 4.0) / shift
        val job = Job(requestId, voice, tempo, sampleRate, tier, adaptive, stopped, toneColorRefPcm)
        activeJobs += job
        val cleanup = {
            store.release(voice.engine)
            speakers.decrementAndGet()
            restartIdleTimer(idleMillis)
        }
        val queue = ArrayDeque<Clip>()
        val clips = ArrayList<Clip>()
        try {
            if (job.cancelled()) return Outcome.STOPPED
            // Inside the guarded region: a preview callback cannot leak the
            // ModelStore lease if it fails. It receives the post-fallback engine.
            onEngineSelected(voice.engine)
            if (job.cancelled()) return Outcome.STOPPED
            if (!sink.start(sampleRate)) return Outcome.STOPPED
            var firstAudio = false
            fun writeSlice(data: ByteArray, size: Int): Boolean {
                val written = sink.write(PcmSlice(data, 0, size))
                if (written && size > 0 && !firstAudio) {
                    firstAudio = true
                    if (requestId == ttfaGeneration.get()) {
                        val ttfa = (clock() - requestedAt).coerceAtLeast(0)
                        lastTtfaNanos = ttfa
                        diagnostic("request $requestId audio firstPcm ttfaMs=${ttfa / 1_000_000}")
                    }
                }
                return written
            }
            fun writePiece(piece: PcmPiece): Boolean {
                try {
                    return writeSlice(piece.data, piece.size)
                } finally {
                    // A sink must not retain the array after write returns.
                    piece.close()
                }
            }
            fun writeSilence(frames: Int): Boolean {
                val lease = pcmBuffers.acquire(frames * 2)
                try {
                    lease.value.fill(0, 0, lease.size)
                } catch (t: Throwable) {
                    lease.close()
                    throw t
                }
                return writePiece(PcmPiece(lease))
            }
            var next = 0
            for (i in plan.indices) {
                if (job.cancelled()) return Outcome.STOPPED
                while (next < plan.size && next <= i + LOOKAHEAD) {
                    val clip = Clip()
                    val planned = plan[next++]
                    // Per-chunk voice (auto-cast segments differ; plain
                    // utterances share the base voice, so tempo is unchanged).
                    val chunkShift = (pitch * 2.0.pow(planned.voice.dsp.pitchSemitones / 12)).coerceIn(0.5, 2.0)
                    val chunkTempo = (rate * planned.voice.dsp.speed).coerceIn(0.25, 4.0) / chunkShift
                    clips += clip
                    queue.addLast(clip)
                    job.rendererScheduled()
                    try {
                        renderer.execute {
                            try {
                                val cool = cooldownMs()
                                if (cool > 0 && !job.cancelled()) {
                                    try {
                                        Thread.sleep(cool.toLong())
                                    } catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                    }
                                }
                                synchronized(job) {
                                    clip.fill { render(planned.text, job, clip, planned.voice, chunkTempo) }
                                }
                            } finally {
                                job.rendererFinished()
                            }
                        }
                    } catch (t: Throwable) {
                        job.rendererFinished()
                        throw t
                    }
                }
                val clip = queue.removeFirst()
                var silence = 0.0
                while (true) {
                    // Do not wait forever for a renderer which is cancelled or
                    // stuck in a native inference call. The next poll notices
                    // QUEUE_FLUSH even when no more PCM is being produced.
                    val pcm = clip.take { job.cancelled() } ?: break
                    var handedOff = false
                    try {
                        silence = Pcm.trailingSilence(pcm.data, sampleRate, pcm.size)
                        if (job.cancelled()) return Outcome.STOPPED
                        val written = writePiece(pcm)
                        handedOff = true
                        if (!written) return Outcome.STOPPED
                    } finally {
                        if (!handedOff) pcm.close()
                    }
                }
                if (job.cancelled() || !clip.complete) return Outcome.STOPPED
                // Clips start with a little silence too.
                val gap = if (i == plan.lastIndex) TAIL_S else plan[i].gapAfter
                val pause = (gap - silence - Pcm.EDGE_KEEP_S).coerceAtLeast(0.0)
                if (job.cancelled() || !writeSilence((pause * sampleRate).toInt())) {
                    return Outcome.STOPPED
                }
            }
            return Outcome.DONE
        } finally {
            val wasCancelled = job.cancelled()
            job.abort.set(true)
            activeJobs -= job
            if (wasCancelled) {
                // Do not make QUEUE_FLUSH wait for a native inference call.
                // Keep the ModelStore lease until this request's renderer has
                // really left the model, then return queued PCM leases.
                background.execute {
                    job.awaitRenderer()
                    clips.forEach { it.close() }
                    cleanup()
                }
            } else {
                // Normal completion and sink failures retain the original
                // synchronous cleanup semantics (including delete-after-speak).
                job.awaitRenderer()
                clips.forEach { it.close() }
                cleanup()
            }
        }
    }

    /** Stop all active synthesis and playback hand-offs without waiting for
     *  ONNX Runtime. The owning request still releases its model after the
     *  renderer has actually left the model lock. */
    fun cancelAll() {
        warmUpGeneration.incrementAndGet()
        prefetchGeneration.incrementAndGet()
        synchronized(prefetchLock) { prefetched.clear() }
        val engines = activeJobs.map { it.voice.engine }.toSet()
        activeJobs.forEach { it.abort.set(true) }
        if (engines.isNotEmpty()) {
            // Abort the in-flight native inference itself (ORT terminate),
            // not just the Kotlin bookkeeping around it.
            synchronized(modelLock) {
                engines.forEach { id -> (store.lruGet(id) as? SpeechModel)?.terminate() }
            }
        }
    }

    // ------------------------------------------------- cross-utterance prefetch

    private fun prefetchKey(
        text: String, voice: SpeechVoice, rate: Double, pitch: Double,
        tier: Tier, adaptive: Boolean, autoCast: Boolean, hasToneRef: Boolean,
    ): String = listOf(
        voice.id, rate, pitch, tier, adaptive, autoCast, hasToneRef, text,
    ).joinToString("|")

    /**
     * Render [text] into a bounded replay buffer (at most
     * [MAX_PREFETCHED_UTTERANCES] utterances, [MAX_PREFETCH_BYTES] each) on
     * the prefetch thread, so a following [speak] with the same key starts
     * playing instantly. Returns false when the buffer is full or the key
     * is already queued/ready. Cancellation: [cancelAll] (onStop/QUEUE_FLUSH)
     * bumps the generation — collecting stops, the buffer is dropped, and
     * the model call is terminated via the shared cancelAll path.
     */
    fun prefetch(
        text: String,
        requested: SpeechVoice,
        rate: Double = 1.0,
        pitch: Double = 1.0,
        tier: Tier = Tier.VIZIPVOICE,
        adaptive: Boolean = true,
        autoCast: Boolean = false,
        toneColorRefPcm: ByteArray? = null,
    ): Boolean {
        if (text.isBlank()) return false
        val key = prefetchKey(text, requested, rate, pitch, tier, adaptive, autoCast, toneColorRefPcm != null)
        val generation = prefetchGeneration.get()
        synchronized(prefetchLock) {
            if (key in prefetched || key in prefetchPending) return false
            if (prefetched.size + prefetchPending.size >= MAX_PREFETCHED_UTTERANCES) return false
            prefetchPending += key
        }
        try {
            prefetchExecutor.execute {
                val stopped = { generation != prefetchGeneration.get() }
                val sink = CollectingSink(stopped)
                var outcome: Outcome? = null
                try {
                    outcome = speakRendered(
                        text, requested, sink, rate, pitch, tier, adaptive,
                        {}, stopped, autoCast, toneColorRefPcm, cooldownMs = chunkCooldownMs,
                    )
                } catch (_: Throwable) {
                    outcome = null // reported honestly by the real speak()
                }
                synchronized(prefetchLock) {
                    prefetchPending -= key
                    if (outcome == Outcome.DONE && !sink.overflow && !stopped()) {
                        prefetched[key] = Prefetched(sink.sampleRate, requested.engine, sink.bytes())
                        while (prefetched.size > MAX_PREFETCHED_UTTERANCES) {
                            prefetched.remove(prefetched.keys.first())
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            synchronized(prefetchLock) { prefetchPending -= key }
            throw t
        }
        return true
    }

    /** True when [text] (same key parts as [prefetch]) is queued or ready. */
    fun prefetchQueued(
        text: String, requested: SpeechVoice,
        rate: Double = 1.0, pitch: Double = 1.0,
        tier: Tier = Tier.VIZIPVOICE, adaptive: Boolean = true,
        autoCast: Boolean = false, hasToneRef: Boolean = false,
    ): Boolean {
        val key = prefetchKey(text, requested, rate, pitch, tier, adaptive, autoCast, hasToneRef)
        return synchronized(prefetchLock) { key in prefetched || key in prefetchPending }
    }

    /** Rendered utterances waiting for replay (tests + diagnostics). */
    fun prefetchedCount(): Int = synchronized(prefetchLock) { prefetched.size }

    /** Replay prefetched PCM through [sink]; TTFA is measured for real. */
    private fun replay(
        hit: Prefetched,
        sink: SpeechSink,
        onEngineSelected: (String) -> Unit,
        stopped: () -> Boolean,
    ): Outcome {
        val requestId = ttfaGeneration.incrementAndGet()
        val requestedAt = clock()
        lastTtfaNanos = null
        if (stopped()) return Outcome.STOPPED
        onEngineSelected(hit.engineId)
        if (stopped()) return Outcome.STOPPED
        if (hit.sampleRate <= 0 || !sink.start(hit.sampleRate)) return Outcome.STOPPED
        var firstAudio = false
        var offset = 0
        val pcm = hit.pcm
        while (offset < pcm.size) {
            if (stopped()) return Outcome.STOPPED
            val n = minOf(REPLAY_SLICE_BYTES, pcm.size - offset)
            val written = sink.write(PcmSlice(pcm, offset, n))
            if (written && n > 0 && !firstAudio) {
                firstAudio = true
                if (requestId == ttfaGeneration.get()) {
                    val ttfa = (clock() - requestedAt).coerceAtLeast(0)
                    lastTtfaNanos = ttfa
                    diagnostic("request $requestId replay firstPcm engine=${hit.engineId} ttfaMs=${ttfa / 1_000_000}")
                }
            }
            if (!written) return Outcome.STOPPED
            offset += n
        }
        return Outcome.DONE
    }

    /** In-memory sink for prefetch renders; aborts past the byte cap. */
    private class CollectingSink(private val stopped: () -> Boolean) : SpeechSink {
        var sampleRate: Int = 0
            private set
        @Volatile var overflow: Boolean = false
            private set
        private val out = ByteArrayOutputStream()

        override fun start(sampleRate: Int): Boolean {
            this.sampleRate = sampleRate
            return !stopped()
        }

        override fun write(pcm: ByteArray): Boolean = write(PcmSlice(pcm))

        override fun write(pcm: PcmSlice): Boolean {
            if (stopped() || overflow) return false
            if (out.size() + pcm.length > MAX_PREFETCH_BYTES) {
                overflow = true
                return false
            }
            out.write(pcm.data, pcm.offset, pcm.length)
            return true
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private class Job(
        val requestId: Long,
        val voice: SpeechVoice,
        val tempo: Double,
        val sampleRate: Int,
        val tier: Tier,
        val adaptive: Boolean,
        externalCancelled: () -> Boolean,
        val toneColorRefPcm: ByteArray? = null,
    ) {
        val abort = AtomicBoolean(false)
        val cancelled: () -> Boolean = { abort.get() || externalCancelled() }
        private val rendererLock = ReentrantLock()
        private val rendererIdle = rendererLock.newCondition()
        private var pendingRenderers = 0

        fun rendererScheduled() {
            rendererLock.lock()
            try {
                pendingRenderers++
            } finally {
                rendererLock.unlock()
            }
        }

        fun rendererFinished() {
            rendererLock.lock()
            try {
                if (--pendingRenderers == 0) rendererIdle.signalAll()
            } finally {
                rendererLock.unlock()
            }
        }

        /** Wait only for this request's tasks, without losing interruption. */
        fun awaitRenderer() {
            var interrupted = false
            rendererLock.lock()
            try {
                while (pendingRenderers > 0) {
                    try {
                        rendererIdle.await()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                rendererLock.unlock()
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Owns a PCM array until the consumer closes this piece. */
    private class PcmPiece(
        val data: ByteArray,
        val size: Int,
        private val lease: BufferLease<ByteArray>? = null,
    ) : AutoCloseable {
        constructor(pcm: ByteArray) : this(pcm, pcm.size)
        constructor(lease: BufferLease<ByteArray>) : this(lease.value, lease.size, lease)

        override fun close() {
            lease?.close()
        }
    }

    /** The audio of one chunk on its way from the renderer to the speaker. */
    private class Clip {
        private val pieces = LinkedBlockingQueue<Any>()

        /** False after the last piece when the chunk was cancelled. */
        var complete = false
            private set

        fun put(pcm: ByteArray) = pieces.add(PcmPiece(pcm))
        fun put(lease: BufferLease<ByteArray>) = pieces.add(PcmPiece(lease))

        /** Run [render], which returns false when cancelled. */
        fun fill(render: () -> Boolean) = pieces.add(
            try {
                render()
            } catch (t: Throwable) {
                t
            },
        )

        /** Next piece, or null at the end/cancellation. Throws what the
         *  renderer threw. Polling keeps a cancelled request from sleeping
         *  forever behind a native renderer. */
        fun take(cancelled: () -> Boolean): PcmPiece? {
            while (true) {
                if (cancelled()) return null
                val piece = try {
                    pieces.poll(10, TimeUnit.MILLISECONDS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                } ?: continue
                return when (piece) {
                    is PcmPiece -> piece
                    is Throwable -> throw piece
                    is Boolean -> {
                        complete = piece
                        null
                    }
                    else -> error("unknown clip piece")
                }
            }
        }

        /** Return queued leases after the renderer has quiesced. */
        fun close() {
            while (true) {
                val piece = pieces.poll() ?: return
                if (piece is PcmPiece) piece.close()
            }
        }
    }

    private fun render(
        text: String, job: Job, clip: Clip, voice: SpeechVoice, tempo: Double,
    ): Boolean {
        if (job.cancelled()) return false
        val light = voice.engine == PIPER &&
            (job.tier == Tier.PIPER || (job.adaptive && tooSlow(PIPER)))
        // The audio is kept without colour: another effect on a sentence, or
        // another voice made of the same speaker, then needs no model.
        val key = listOf(
            "plain", voice.engine, voice.entry.voice, voice.entry.lang, tempo, job.sampleRate, light, text,
        ).joinToString("|")
        val toneRef = job.toneColorRefPcm
        /** Emit floats as pooled PCM pieces (streaming colour output). */
        fun emitPieces(wav: FloatArray) {
            var at = 0
            while (at < wav.size) {
                val end = minOf(at + STREAM_PIECE_SAMPLES, wav.size)
                val piece = if (at == 0 && end == wav.size) wav else wav.copyOfRange(at, end)
                val lease = pcmBuffers.acquire(piece.size * 2)
                var resolved = false
                try {
                    Pcm.toPcm16(piece, lease.value)
                    clip.put(lease)
                    resolved = true
                } finally {
                    if (!resolved) lease.close()
                }
                at = end
            }
        }
        /**
         * Colour a whole plain chunk (cache hits, tone-color path) through
         * the streaming processor in one process() call, then emit pieces.
         * For shelf/reverb this is sample-identical to the offline colour;
         * radio differs only by the documented fixed-ceiling gain.
         */
        fun putColouredStreamed(plain: ByteArray) {
            val toned = if (toneRef != null) {
                NativeVoiceCore.toneColorTransfer(toneRef, plain, job.sampleRate, TONE_COLOR_STRENGTH)
                    ?: plain
            } else plain
            val fx = StreamingVoiceFx.create(voice.dsp, job.sampleRate)
            if (fx == null) {
                val lease = pcmBuffers.acquire(toned.size)
                var resolved = false
                try {
                    toned.copyInto(lease.value, 0, 0, lease.size)
                    clip.put(lease)
                    resolved = true
                } finally {
                    if (!resolved) lease.close()
                }
                return
            }
            try {
                var wav = fx.process(Pcm.fromPcm16(toned))
                val tail = ArrayList<FloatArray>()
                fx.flush { tail += it }
                if (!voice.dsp.radio) {
                    // Match offline colour() exactly: a chunk whose peak
                    // would clip is rescaled whole (0.891/peak in Double),
                    // never clamped per sample. Recomputing through the
                    // offline path only in that case keeps the streaming
                    // processor bit-identical everywhere else (gain 1.0)
                    // and makes first render == cache render == offline.
                    var peak = 0f
                    for (v in wav) if (v.isFinite() && abs(v) > peak) peak = abs(v)
                    if (peak >= 0.999f) {
                        // Offline path is length-authoritative: drop the
                        // streaming tail rather than emit it twice.
                        wav = voice.dsp.colour(Pcm.fromPcm16(toned), job.sampleRate)
                        tail.clear()
                    }
                }
                emitPieces(wav)
                for (extra in tail) emitPieces(extra)
            } finally {
                fx.close()
            }
        }
        cache.get(key)?.let {
            diagnostic("request ${job.requestId} cache=${voice.engine}")
            if (toneRef != null || voice.dsp.colours) {
                val dspAt = System.nanoTime()
                putColouredStreamed(it)
                diagnostic("request ${job.requestId} dspMs=${(System.nanoTime() - dspAt) / 1_000_000}")
            } else clip.put(it)
            return true
        }

        val modelStartedAt = System.nanoTime()
        prioritize(voice.engine)
        val (model, release) = renderingModel(voice.engine, threadCount())
        diagnostic(
            "request ${job.requestId} model=${voice.engine} " +
                "readyMs=${(System.nanoTime() - modelStartedAt) / 1_000_000}",
        )
        try {
            val request = SpeechModel.Request(text, voice.entry, tempo, light, job.cancelled)
            val all = ByteArrayOutputStream()
            val startedAt = System.nanoTime()
            var firstPieceAt: Long? = null
            val done = model.render(request) { wav ->
                if (firstPieceAt == null) {
                    val firstAt = System.nanoTime()
                    firstPieceAt = firstAt
                    diagnostic(
                        "request ${job.requestId} firstPieceMs=${(firstAt - startedAt) / 1_000_000}",
                    )
                }
                if (voice.dsp.colours || toneRef != null) {
                    // Keep the plain PCM for the cache; colour is applied to
                    // the whole chunk below (see putColouredStreamed).
                    all.write(Pcm.toPcm16(wav))
                } else {
                    val lease = pcmBuffers.acquire(wav.size * 2)
                    var resolved = false
                    try {
                        Pcm.toPcm16(wav, lease.value)
                        all.write(lease.value, 0, lease.size)
                        clip.put(lease)
                        resolved = true
                    } finally {
                        if (!resolved) lease.close()
                    }
                }
            }
            diagnostic(
                "request ${job.requestId} renderMs=${(System.nanoTime() - startedAt) / 1_000_000}",
            )
            if (!done) return false
            val plain = all.toByteArray()
            if (toneRef != null || voice.dsp.colours) {
                val dspAt = System.nanoTime()
                putColouredStreamed(plain)
                diagnostic(
                    "request ${job.requestId} dspMs=${(System.nanoTime() - dspAt) / 1_000_000}",
                )
            }
            val took = (System.nanoTime() - startedAt) / 1e9
            if (!light) {
                val slow = took * job.sampleRate > plain.size / 2 * 0.9
                slowChunks[voice.engine] = if (slow) (slowChunks[voice.engine] ?: 0) + 1 else 0
            }
            try {
                cache.put(key, plain)
            } catch (e: IOException) {
                // Storage full: speaking matters more than caching.
            }
            return true
        } finally {
            release()
        }
    }

    /** Load and register a model. Call with [modelLock] held. */
    private fun loadModel(engineId: String, threads: Int): SpeechModel {
        val loaded = loadWithThreads?.invoke(engineId, store.dirFor(engineId), threads)
            ?: load(engineId, store.dirFor(engineId))
        try {
            store.touch(engineId, loaded) { loaded.close() }
            loadedThreads[engineId] = threads.coerceAtLeast(1)
            return loaded
        } catch (t: Throwable) {
            loaded.close()
            throw t
        }
    }

    /** Keep pinned and preview engines resident, but do not keep every unused
     *  engine in RAM. ModelStore still protects active speak leases. */
    private fun makeRoom(engineId: String) {
        EngineCatalog.ENGINES
            .filter { it != engineId && !isResident(it) }
            .forEach(::unload)
    }

    /** Acquire a session for one render. If the adaptive thread count changed
     *  and nobody is using the old session, replace it before this render.
     *  The returned lease must be released after [SpeechModel.render]. */
    private fun renderingModel(engineId: String, threads: Int): Pair<SpeechModel, () -> Unit> =
        synchronized(modelLock) {
            val wantedThreads = threads.coerceAtLeast(1)
            var current = store.lruGet(engineId) as? SpeechModel
            val active = renderingModels[engineId] ?: 0
            if (current != null && loadedThreads[engineId] != wantedThreads && active == 0) {
                store.evict(engineId)
                loadedThreads.remove(engineId)
                current = null
            }
            if (current == null) makeRoom(engineId)
            val selected = current ?: run {
                val loadStartedAt = System.nanoTime()
                diagnostic("load $engineId start")
                try {
                    loadModel(engineId, wantedThreads)
                } finally {
                    diagnostic(
                        "load $engineId endMs=${(System.nanoTime() - loadStartedAt) / 1_000_000}",
                    )
                }
            }
            diagnostic("model $engineId ${if (current == null) "loaded" else "reused"}")
            renderingModels[engineId] = active + 1
            val released = AtomicBoolean(false)
            val release = {
                if (released.compareAndSet(false, true)) {
                    synchronized(modelLock) {
                        val left = (renderingModels[engineId] ?: 1) - 1
                        if (left > 0) renderingModels[engineId] = left
                        else renderingModels.remove(engineId)
                    }
                }
            }
            selected to release
        }

    /** Call with [modelLock] held: then nobody can start using the model. */
    private fun unload(engineId: String) {
        if (store.state(engineId) != ModelStore.State.IN_USE) {
            store.evict(engineId)
            loadedThreads.remove(engineId)
        }
    }

    /** Free models without a service pin or preview lease unless they are
     *  speaking. Active renders and model-store leases remain protected. */
    fun unloadIfIdle() = synchronized(modelLock) {
        EngineCatalog.ENGINES.filter { !isResident(it) }.forEach(::unload)
    }

    // --------------------------------------------------------------- silence

    /** Running [speak] calls. */
    private val speakers = AtomicInteger()
    private var idleTimer: ScheduledFuture<*>? = null
    private val idleListeners = CopyOnWriteArraySet<() -> Unit>()

    /** [listener] runs, on a thread of the engine, after 30 s of silence. */
    fun addIdleListener(listener: () -> Unit) {
        idleListeners += listener
    }

    fun removeIdleListener(listener: () -> Unit) {
        idleListeners -= listener
    }

    /** Free the memory soon, without waiting for it: closing a model is slow. */
    fun unloadSoon() = restartIdleTimer(0)

    private fun restartIdleTimer(delay: Long) = synchronized(cleaner) {
        idleTimer?.cancel(false)
        idleTimer = cleaner.schedule(::onIdle, delay, TimeUnit.MILLISECONDS)
    }

    private fun onIdle() {
        // Whoever is speaking now starts the timer again at the end. One who
        // starts right after this check loads the model again: slower, not wrong.
        if (speakers.get() > 0) return
        unloadIfIdle()
        // Drop the disk-backed PCM cache after a book too; transient render
        // buffers can then be reclaimed instead of keeping a large re-read set.
        cache.trim()
        pcmBuffers.clear()
        idleListeners.forEach { it() }
    }

    // ------------------------------------------------------------ downloads

    /**
     * Download an engine or a voice pack in the background. The UI follows
     * [ModelStore.state], [ModelStore.progress] and [downloadError].
     */
    fun download(id: String) {
        if (!pendingDownloads.add(id)) return
        downloadErrors.remove(id)
        downloader.execute { downloadBlocking(id) }
    }

    /**
     * The blocking download body (register + fetch + verify), shared by the
     * in-process executor above and by ModelDownloadWorker. Errors land in
     * [downloadError] exactly like the in-process path; [isCancelled] lets
     * WorkManager stop us (unique-work cancel), [onProgress] drives the
     * worker's foreground notification.
     */
    fun downloadBlocking(
        id: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        if (id !in pendingDownloads) pendingDownloads.add(id)
        downloadErrors.remove(id)
        try {
            if (id !in pendingDownloads || isCancelled()) return // cancelled while waiting
            val pack = registry.packs.firstOrNull { it.id == id }
            if (pack != null && outdated(pack)) store.delete(id)
            store.register(
                if (pack != null) EngineCatalog.packSpec(pack, packBase)
                else EngineCatalog.engineSpec(id, registry),
            )
            store.download(id) { done, total ->
                if (id !in pendingDownloads || isCancelled()) throw ModelStore.CancelledException(id)
                onProgress(done, total)
            }
        } catch (_: ModelStore.CancelledException) {
            // Half a model is of no use, unless it was asked for again.
            if (id !in pendingDownloads) store.delete(id)
        } catch (e: Exception) {
            downloadErrors[id] = e.message ?: e.javaClass.simpleName
        } finally {
            pendingDownloads.remove(id)
        }
    }

    /**
     * Durable download via WorkManager (Hạng mục 3): survives the user
     * leaving the app, resumes via HTTP Range (ModelStore), and only ever
     * runs after an explicit tap — enqueueing happens here and nowhere else.
     * Unique work per package id, so double-taps cannot double-download.
     */
    fun enqueueDownload(context: Context, id: String) {
        pendingDownloads.add(id)
        downloadErrors.remove(id)
        try {
            val request = androidx.work.OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(androidx.work.workDataOf(ModelDownloadWorker.KEY_ID to id))
                .setConstraints(
                    androidx.work.Constraints.Builder()
                        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, java.util.concurrent.TimeUnit.SECONDS)
                .addTag(TAG_MODEL_DOWNLOAD)
                .build()
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(workName(id), androidx.work.ExistingWorkPolicy.KEEP, request)
        } catch (t: Throwable) {
            // WorkManager unavailable (rare OEM/init failure): the old
            // in-process path is still a correct, if less durable, download.
            diagnostic("enqueueDownload fallback id=$id error=${t.javaClass.simpleName}")
            download(id)
        }
    }

    /** Cancel a (possibly WorkManager-owned) download of [id]. */
    fun cancelEnqueuedDownload(context: Context, id: String) {
        try {
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(workName(id))
        } catch (_: Throwable) {
            // remove() below still stops the in-process loop via ModelStore.
        }
        remove(id)
    }

    private fun workName(id: String): String = "model-download-$id"


    /** Remove an engine or a pack; a running or waiting download of it stops. */
    fun remove(id: String) {
        pendingDownloads.remove(id)
        downloadErrors.remove(id)
        background.execute { store.delete(id) }
    }

    fun downloading(id: String): Boolean = id in pendingDownloads

    fun downloadError(id: String): String? = downloadErrors[id]

    companion object {
        private val SAMPLE_RATES = mapOf(
            PIPER to OrtPiperSynthesizer.SAMPLE_RATE,
            VIZIPVOICE to OrtZipVoiceSynthesizer.SAMPLE_RATE,
            KOKORO to KokoroSynthesizer.SAMPLE_RATE,
        )

        const val TAG_MODEL_DOWNLOAD = "model-download"

        /** Chunks rendered ahead of the one that is playing. */
        private const val LOOKAHEAD = 2

        /** Utterances rendered ahead across QUEUE_ADD boundaries (spec: 2). */
        const val MAX_PREFETCHED_UTTERANCES = 2

        /** Per-utterance replay buffer cap (~5.5 min at 24 kHz/16-bit). */
        const val MAX_PREFETCH_BYTES = 16 * 1024 * 1024

        private const val REPLAY_SLICE_BYTES = 8192

        /** Above this many chars the native slicer gets first pass. */
        private const val LONG_TEXT_CHARS = 2000

        /**
         * Nano lead-piece windows: clause punctuation preferred at
         * 35..65 chars; forced word-boundary cut at 40..55 (nearest 45)
         * when the sentence has no punctuation there. Long enough to
         * sound like a phrase, short enough to start speaking in ~1-2 s.
         */
        private const val FIRST_PIECE_MAX_CHARS = 65
        private const val FIRST_PIECE_MIN_CHARS = 35
        private const val FIRST_PIECE_WORD_MIN = 40
        private const val FIRST_PIECE_WORD_MAX = 55
        private const val FIRST_PIECE_WORD_TARGET = 45

        private const val GAP_MINOR = 0.30
        private const val GAP_SENTENCE = 0.50

        /** Streaming colour block (~100 ms at 24 kHz). */
        private const val STREAM_PIECE_SAMPLES = 2_400

        /** Anime tone-color blend: 0 = copy, 1 = full envelope transfer. */
        private const val TONE_COLOR_STRENGTH = 0.7f

        /** Readers send one sentence per request; keep them apart. */
        private const val TAIL_S = 0.35

        /** Unload the models after this much silence. */
        const val IDLE_MILLIS = 30_000L

        private const val PARALLEL_DOWNLOADS = 3

        private const val CACHE_BYTES = 64L * 1024 * 1024 // 11 to 22 minutes

        private const val TAG = "VinextVoiceTTFA"

        /** User reference clips for instant cloning (3–8 s wav + transcript). */
        private const val CLONE_DIR = "voice_clones"

        @Volatile
        private var instance: SpeechEngine? = null

        fun get(context: Context): SpeechEngine = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context): SpeechEngine {
            fun asset(path: String) = context.assets.open(path).use { it.readBytes() }
            val vietnamese by lazy { SyllableTableG2p.fromAssets(context) }
            val international = IntlG2p(::asset)
            return SpeechEngine(
                registry = VoiceRegistry.fromAssets(context),
                pronunciation = Pronunciation.fromAssets(context),
                store = ModelStore(File(context.filesDir, "models")),
                cache = LruArtifactCache(File(context.cacheDir, "speech"), CACHE_BYTES),
                threadCount = { DeviceState(context).cpuThreads },
                chunkCooldownMs = { DeviceState(context).cooldownMs() },
                diagnostics = { Log.d(TAG, it) },
                prioritize = { engineId ->
                    // The threads ONNX Runtime starts while loading inherit it.
                    Process.setThreadPriority(
                        if (engineId == PIPER) Process.THREAD_PRIORITY_LESS_FAVORABLE
                        else Process.THREAD_PRIORITY_DEFAULT,
                    )
                },
                loadWithThreads = { engineId, dir, threads ->
                    when (engineId) {
                        // Piper-Vi is one VITS pass: it keeps its own small
                        // thread cap (fastThreads) so a battery-saver render
                        // cannot grab every core from the reader.
                        PIPER -> PiperModel(
                            OrtPiperSynthesizer.load(dir, DeviceState(context).fastThreads),
                            vietnamese,
                        )
                        VIZIPVOICE -> ZipVoiceModel(
                            OrtZipVoiceSynthesizer.load(dir, threads),
                            ZipVoiceVoices.load(dir),
                            CharTokenizer.load(dir),
                            CloneStore(File(context.filesDir, CLONE_DIR)),
                        )
                        KOKORO -> KokoroModel(
                            KokoroSynthesizer.load(dir, threads), international::forLanguage,
                        )
                        else -> error("unknown engine $engineId")
                    }
                },
            )
        }
    }
}
