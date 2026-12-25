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

/**
 * System TTS engine entry point (`android.intent.action.TTS_SERVICE`).
 *
 * All the work is in [SpeechEngine]; this class translates between it and the
 * framework. The framework calls [onSynthesizeText] on one thread, one request
 * at a time, and closes the request when it returns, so audio must be
 * delivered before returning. It starts the next queued request while the
 * previous one is still playing, which is what keeps line-by-line readers
 * gapless.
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

    override fun onCreate() {
        // The framework asks for languages and voices inside super.onCreate().
        engine = SpeechEngine.get(this)
        // Keep the lightweight model resident for system-TTS voice changes.
        // Other engines remain on demand; unpin on destroy releases it again.
        engine.pin(EngineCatalog.NANO)
        super.onCreate()
        engine.addIdleListener(onIdle)
        engine.warmUp()
    }

    override fun onDestroy() {
        cancelRequests()
        engine.removeIdleListener(onIdle)
        engine.unpin(EngineCatalog.NANO)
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
    }

    override fun onStop() {
        // This method must not wait for a renderer or an AudioTrack callback.
        // cancelAll() only marks jobs; the request thread releases them later.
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
        try {
            reading.speak {
                if (!state.isCancelled()) synthesize(request, callback, state::isCancelled)
            }
        } catch (t: Throwable) {
            if (!state.isCancelled()) {
                Log.e(TAG, "synthesis failed", t)
                callback.error(TextToSpeech.ERROR_SYNTHESIS)
            }
        } finally {
            synchronized(requestLock) { activeRequests -= state }
        }
    }

    private fun synthesize(
        request: SynthesisRequest,
        callback: SynthesisCallback,
        cancelled: () -> Boolean,
    ) {
        val lang = tagOf(request.language, request.country, request.variant)
        val text = textOf(request)
        // Readers that never set a language send the phone's own (say en-US):
        // Vietnamese text is still ours to read.
        val voice = engine.resolve(request.voiceName?.takeIf { it.isNotEmpty() }, lang).let {
            if (it?.engine != EngineCatalog.KOKORO && it != null) it
            else if (LanguageSegmenter.looksVietnamese(text, it?.entry?.lang ?: lang)) engine.defaultVoice
            else it
        }
        if (voice == null) {
            if (cancelled()) return
            Log.w(TAG, "no voice for name=${request.voiceName} lang=$lang")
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

        val fx = SpeechFx.of { request.params?.getString(it) }
        val device = DeviceState(this)
        val outcome = engine.speak(
            text, SpeechFx.apply(fx, voice), sink,
            // Android defines both values as percentages: 100 = 1.0x and
            // 145 = 1.45x. SpeechEngine applies them to tempo and playback
            // rate respectively, without reloading the speaker model.
            rate = request.speechRate / 100.0,
            pitch = request.pitch / 100.0,
            tier = device.tier,
            adaptive = device.mode.adaptive,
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

    @Suppress("DEPRECATION")
    private fun textOf(request: SynthesisRequest): String =
        if (Build.VERSION.SDK_INT >= 23) {
            request.charSequenceText?.toString().orEmpty()
        } else {
            request.text.orEmpty()
        }

    companion object {
        private const val TAG = "VinextVoice"

        /** Countries of the registry languages without one. */
        private val DEFAULT_COUNTRY = mapOf(
            "vi" to "vn", "ja" to "jp", "zh" to "cn", "hi" to "in", "es" to "es", "fr" to "fr", "it" to "it",
        )
    }
}
