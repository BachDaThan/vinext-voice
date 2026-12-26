package com.vinext.voice

import android.media.AudioFormat
import android.os.Build
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.MissingResourceException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * System TTS engine entry point (`android.intent.action.TTS_SERVICE`).
 *
 * All the work is in [SpeechEngine]; this class translates between it and the
 * framework.
 *
 * Utterance queue + cross-utterance prefetch (Hạng mục 1.1): the framework
 * calls [onSynthesizeText] on binder threads, sometimes pipelining the next
 * QUEUE_ADD utterance while the previous one is still being delivered.
 * Each call snapshots its request, enqueues it, and blocks its binder
 * thread until delivery completes. One delivery thread speaks in order;
 * before speaking utterance N it submits utterance N+1 (already queued)
 * for prefetch rendering, so when N finishes the next sentence replays
 * from the bounded prefetch buffer instead of paying first-chunk latency.
 * When the framework does NOT pipeline (the common sequential case) the
 * queue stays one deep and behaviour is exactly the direct path.
 *
 * [onStop] / QUEUE_FLUSH bumps the generation: queued utterances are
 * dropped, the delivery thread's current utterance is cancelled (engine
 * jobs abort AND the in-flight ORT run is terminated), prefetches die.
 */
class VinextVoiceService : TextToSpeechService() {

    private lateinit var engine: SpeechEngine

    /* A stop belongs to the requests which existed when it happened. A new
     * request gets a newer generation, so an old request can never be revived
     * by resetting a shared "stopped" flag. */
    private val requestLock = Any()
    private val activeRequests = HashSet<RequestState>()

    @Volatile
    private var requestGeneration = 0L

    private inner class RequestState(val generation: Long) {
        @Volatile
        var cancelled = false

        fun isCancelled(): Boolean =
            cancelled || generation != this@VinextVoiceService.requestGeneration
    }

    /** Immutable copy of a SynthesisRequest (valid after the call returns). */
    private class Snapshot(
        val text: String,
        val voiceName: String?,
        val language: String?,
        val country: String?,
        val variant: String?,
        val speechRate: Int,
        val pitch: Int,
        val params: Map<String, String>,
    )

    private class Pending(
        val snapshot: Snapshot,
        val state: RequestState,
        val callback: SynthesisCallback,
    ) {
        val done = CountDownLatch(1)
        fun isStale(): Boolean = state.isCancelled()
    }

    private val queue = LinkedBlockingQueue<Pending>(MAX_QUEUED_UTTERANCES)
    @Volatile
    private var deliveryThread: Thread? = null

    override fun onCreate() {
        // The framework asks for languages and voices inside super.onCreate().
        engine = SpeechEngine.get(this)
        // Keep the lightweight model resident for system-TTS voice changes.
        // Other engines remain on demand; unpin on destroy releases it again.
        engine.pin(EngineCatalog.PIPER)
        super.onCreate()
        engine.addIdleListener(onIdle)
        engine.warmUp()
        deliveryThread = Thread({ deliveryLoop() }, "vinext-delivery").apply {
            isDaemon = true
            start()
        }
    }

    override fun onDestroy() {
        cancelRequests()
        engine.removeIdleListener(onIdle)
        engine.unpin(EngineCatalog.PIPER)
        super.onDestroy()
        reading.end()
        engine.unloadSoon()
    }

    // ------------------------------------------------------------ background

    private val reading by lazy { ReadingState(this) }

    /** 30 s without speech: the models are unloaded and the notification goes. */
    private val onIdle: () -> Unit = { reading.end() }

    // ------------------------------------------------------- language support

    /** The framework passes ISO-639-2/ISO-3166 alpha-3 ("vie", "VNM") while
     *  the registry uses alpha-2 ("vi", "en-US"); unknown codes pass through. */
    private fun alpha2(code: String, candidates: Array<String>, iso3: (String) -> String): String =
        candidates.firstOrNull {
            try {
                iso3(it).equals(code, ignoreCase = true)
            } catch (_: MissingResourceException) {
                false
            }
        } ?: code

    private fun tagOf(lang: String?, country: String?, variant: String?): String {
        val parts = ArrayList<String>(3)
        if (!lang.isNullOrEmpty()) {
            parts.add(alpha2(lang, Locale.getISOLanguages()) { Locale(it).isO3Language })
        }
        if (!country.isNullOrEmpty()) {
            parts.add(alpha2(country, Locale.getISOCountries()) { Locale("", it).isO3Country })
        }
        if (!variant.isNullOrEmpty()) parts.add(variant)
        return parts.joinToString("-")
    }

    private fun supportLevel(tag: String): Int {
        val voice = engine.resolve(null, tag) ?: return TextToSpeech.LANG_NOT_SUPPORTED
        // Vietnamese stays selectable before the first download: some Android
        // versions refuse an engine whose own language is missing.
        if (voice.engine == EngineCatalog.KOKORO && !engine.canSpeak(voice)) {
            return TextToSpeech.LANG_MISSING_DATA
        }
        val country = Router.fold(tag).split('-').getOrNull(1)
        return if (country == (Router.fold(voice.entry.lang).split('-').getOrNull(1) ?: DEFAULT_COUNTRY[voice.entry.lang])) {
            TextToSpeech.LANG_COUNTRY_AVAILABLE
        } else {
            TextToSpeech.LANG_AVAILABLE
        }
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int =
        supportLevel(tagOf(lang, country, variant))

    /** Pre-API-18 query only; the engine's default language is Vietnamese. */
    override fun onGetLanguage(): Array<String> = arrayOf("vie", "VNM", "")

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        supportLevel(tagOf(lang, country, variant))

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        engine.resolve(null, tagOf(lang, country, variant))?.platformName

    // ----------------------------------------------------------- voice listing

    /** Kept until an engine or a pack comes or goes: clients ask often. */
    @Volatile
    private var listed: Pair<Long, List<Voice>>? = null

    override fun onGetVoices(): List<Voice> {
        val version = engine.store.version // before the voices, so a change is seen next time
        listed?.takeIf { it.first == version }?.let { return it.second }
        return engine.voices().map { it.entry.toAndroidVoice(installed = engine.canSpeak(it)) }
            .also { listed = version to it }
    }

    override fun onIsValidVoiceName(voiceName: String?): Int = onLoadVoice(voiceName)

    override fun onLoadVoice(voiceName: String?): Int =
        if (engine.voice(voiceName) != null) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    // --------------------------------------------------------------- synthesis

    private fun cancelRequests() {
        synchronized(requestLock) {
            requestGeneration++
            activeRequests.forEach { it.cancelled = true }
            if (::engine.isInitialized) engine.cancelAll()
        }
        // Wake binder threads waiting on queued utterances: they are gone.
        while (true) {
            val pending = queue.poll() ?: break
            pending.done.countDown()
        }
    }

    override fun onStop() {
        // This method must not wait for a renderer or an AudioTrack callback.
        // cancelAll() only marks jobs and terminates their ORT runs; the
        // delivery thread releases them afterwards.
        cancelRequests()
        reading.end()
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (callback == null) return
        if (request == null) {
            callback.error(TextToSpeech.ERROR_INVALID_REQUEST)
            return
        }
        val state = synchronized(requestLock) {
            RequestState(requestGeneration).also { activeRequests += it }
        }
        val pending = Pending(snapshotOf(request), state, callback)
        // The delivery thread owns ordering from here; this binder thread
        // waits so the framework sees the same synchronous contract as a
        // direct implementation (SynthesisCallback dies when we return).
        // The callback travels with the utterance: binder calls of one
        // utterance are never mixed with another's audio.
        try {
            var queued = false
            while (!queued && !state.isCancelled()) {
                queued = queue.offer(pending, 50, TimeUnit.MILLISECONDS)
            }
            if (!queued) {
                pending.done.countDown()
            } else {
                while (!pending.done.await(50, TimeUnit.MILLISECONDS)) {
                    if (state.isCancelled() && queue.remove(pending)) {
                        pending.done.countDown()
                        break
                    }
                    if (deliveryThread?.isAlive != true) {
                        // Delivery died unexpectedly: speak inline rather than hang.
                        queue.remove(pending)
                        synthesizeInline(pending)
                        pending.done.countDown()
                        break
                    }
                }
            }
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            state.cancelled = true
            queue.remove(pending)
        } finally {
            synchronized(requestLock) { activeRequests -= state }
        }
    }

    @Suppress("DEPRECATION")
    private fun snapshotOf(request: SynthesisRequest): Snapshot {
        val text = if (Build.VERSION.SDK_INT >= 23) {
            request.charSequenceText?.toString().orEmpty()
        } else {
            request.text.orEmpty()
        }
        // The framework parks non-String values in this Bundle (Integer
        // rate/pitch, an AudioAttributes object...): bundle.getString()
        // would log a ClassCastException per key on every utterance.
        // Read values type-checked instead (see stringParams).
        val params = try {
            request.params?.let { bundle -> stringParams(bundle.keySet()) { bundle.get(it) } }
                ?: emptyMap()
        } catch (_: Throwable) {
            // A hostile Bundle must not take synthesis down with it.
            emptyMap()
        }
        return Snapshot(
            text = text,
            voiceName = request.voiceName?.takeIf { it.isNotEmpty() },
            language = request.language,
            country = request.country,
            variant = request.variant,
            speechRate = request.speechRate,
            pitch = request.pitch,
            params = params,
        )
    }

    private fun synthesizeInline(pending: Pending) {
        try {
            reading.speak {
                if (!pending.isStale()) deliver(pending.snapshot, pending.state::isCancelled, pending.callback)
            }
        } catch (t: Throwable) {
            if (!pending.isStale()) {
                Log.e(TAG, "synthesis failed", t)
                runCatching { pending.callback.error(TextToSpeech.ERROR_SYNTHESIS) }
            }
        }
    }

    /** Speak queued utterances in order; prefetch the next one meanwhile. */
    private fun deliveryLoop() {
        while (true) {
            val pending = try {
                queue.take()
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            try {
                if (!pending.isStale()) {
                    prefetchNextInQueue()
                    reading.speak {
                        if (!pending.isStale()) {
                            deliver(pending.snapshot, pending.state::isCancelled, pending.callback)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!pending.isStale()) Log.e(TAG, "delivery failed", t)
            } finally {
                pending.done.countDown()
            }
        }
    }

    private fun prefetchNextInQueue() {
        val next = queue.peek() ?: return
        if (next.isStale()) return
        try {
            val voice = resolveVoice(next.snapshot) ?: return
            val device = DeviceState(this)
            engine.prefetch(
                text = next.snapshot.text,
                requested = voice,
                rate = next.snapshot.speechRate / 100.0,
                pitch = next.snapshot.pitch / 100.0,
                tier = device.tier,
                adaptive = device.mode.adaptive,
                autoCast = resolveAutoCast(next.snapshot, device),
                toneColorRefPcm = resolveToneRef(voice, device),
            )
        } catch (t: Throwable) {
            // Prefetch is an optimisation; the real speak() reports errors.
            Log.w(TAG, "prefetch submission failed: ${t.message}")
        }
    }

    private fun resolveVoice(snapshot: Snapshot): SpeechVoice? {
        val lang = tagOf(snapshot.language, snapshot.country, snapshot.variant)
        val found = engine.resolve(snapshot.voiceName, lang)
        // Readers that never set a language send the phone's own (say en-US):
        // Vietnamese text is still ours to read.
        return if (found?.engine != EngineCatalog.KOKORO && found != null) {
            found
        } else if (LanguageSegmenter.looksVietnamese(snapshot.text, found?.entry?.lang ?: lang)) {
            engine.defaultVoice
        } else {
            found
        }
    }

    private fun resolveAutoCast(snapshot: Snapshot, device: DeviceState): Boolean {
        val param = snapshot.params["autocast"] ?: snapshot.params["com.vinext.voice:autocast"]
        return when (param?.trim()?.lowercase()) {
            "0", "false", "off" -> false
            "1", "true", "on" -> true
            else -> device.autoCast
        }
    }

    private fun resolveToneRef(voice: SpeechVoice, device: DeviceState): ByteArray? {
        if (!device.toneColor) return null
        return device.toneColorRefPcm16(engine.baseSampleRate(voice.engine))
    }

    private fun deliver(
        snapshot: Snapshot,
        cancelled: () -> Boolean,
        callback: SynthesisCallback,
    ) {
        val lang = tagOf(snapshot.language, snapshot.country, snapshot.variant)
        val voice = resolveVoice(snapshot)
        if (voice == null) {
            if (cancelled()) return
            Log.w(TAG, "no voice for name=${snapshot.voiceName} lang=$lang")
            callback.error(TextToSpeech.ERROR_SYNTHESIS)
            return
        }

        var started = false
        fun start(sampleRate: Int): Boolean {
            if (cancelled()) return false
            started = true
            return callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1) ==
                TextToSpeech.SUCCESS
        }
        val sink = object : SpeechSink {
            override fun start(sampleRate: Int) = start(sampleRate)

            override fun write(pcm: ByteArray): Boolean = write(PcmSlice(pcm))

            override fun write(pcm: PcmSlice): Boolean {
                var offset = 0
                while (offset < pcm.length) {
                    if (cancelled()) return false
                    // An even length keeps 16-bit samples whole. The callback
                    // copies synchronously; the pooled array is released after
                    // this method returns.
                    val n = minOf(callback.maxBufferSize and 1.inv(), pcm.length - offset)
                    if (n <= 0) return false
                    if (callback.audioAvailable(pcm.data, pcm.offset + offset, n) != TextToSpeech.SUCCESS) {
                        return false
                    }
                    offset += n
                }
                return !cancelled()
            }
        }

        val fx = SpeechFx.of { snapshot.params[it] }
        val device = DeviceState(this)
        val outcome = engine.speak(
            snapshot.text, SpeechFx.apply(fx, voice), sink,
            // Android defines both values as percentages: 100 = 1.0x and
            // 145 = 1.45x. SpeechEngine applies them to tempo and playback
            // rate respectively, without reloading the speaker model.
            rate = snapshot.speechRate / 100.0,
            pitch = snapshot.pitch / 100.0,
            tier = device.tier,
            adaptive = device.mode.adaptive,
            autoCast = resolveAutoCast(snapshot, device),
            toneColorRefPcm = resolveToneRef(voice, device),
            stopped = cancelled,
        )
        when (outcome) {
            SpeechEngine.Outcome.DONE -> {
                if (cancelled()) return
                // Nothing to read ("***"): a valid, empty utterance.
                if (!started) start(16_000)
                if (!cancelled()) callback.done()
            }
            SpeechEngine.Outcome.STOPPED -> Unit // the framework closes it
            SpeechEngine.Outcome.MODEL_MISSING -> {
                if (cancelled()) return
                Log.w(TAG, "the model of ${voice.id} is not downloaded yet")
                callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            }
        }
    }

    companion object {
        private const val TAG = "VinextVoice"
        private const val MAX_QUEUED_UTTERANCES = 16

        /** Countries of the registry languages without one. */
        private val DEFAULT_COUNTRY = mapOf(
            "vi" to "vn", "ja" to "jp", "zh" to "cn", "hi" to "in", "es" to "es", "fr" to "fr", "it" to "it",
        )
    }
}

/**
 * Copy the String-valued entries of a synthesis-params Bundle.
 *
 * Framework bundles mix types: `rate`/`pitch` arrive as [Integer], the
 * request's `audioAttributes` as an AudioAttributes object. Calling
 * `getString` on those logs a ClassCastException per key (observed on
 * Galaxy A71 logcat for every utterance), so values are read with the
 * type-checked `get`: Strings pass through, Numbers render decimal,
 * anything else (AudioAttributes and friends) is skipped — none of our
 * consumers ([SpeechFx.of], the autocast toggle) read non-text params.
 *
 * [get] is the bundle read itself, injected so the conversion is
 * unit-testable without an Android Bundle.
 */
internal fun stringParams(keys: Collection<String>, get: (String) -> Any?): Map<String, String> {
    val out = HashMap<String, String>()
    for (key in keys) {
        val value = try {
            get(key)
        } catch (_: Throwable) {
            null
        } ?: continue
        val text = when (value) {
            is String -> value
            is Number -> value.toString()
            else -> continue
        }
        out[key] = text
    }
    return out
}
