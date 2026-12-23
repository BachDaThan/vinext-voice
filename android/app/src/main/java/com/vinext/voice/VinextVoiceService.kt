package com.vinext.voice

import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import com.vinext.voice.g2p.G2p
import com.vinext.voice.g2p.G2pFactory
import com.vinext.voice.g2p.SyllableTableG2p
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.MissingResourceException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * System TTS engine entry point (`android.intent.action.TTS_SERVICE`).
 *
 * Request pipeline (every stage real and unit-tested):
 *   UtteranceBuffer (coalesce <150 ms bursts)
 *     -> Pronunciation.expand (HP -> "hát pê", ...)
 *     -> gear switch (EngineMode + BatteryPolicy -> engine filter)
 *     -> LanguageSegmenter (auto code-switch vi/ja/en)
 *     -> Router (per segment language; python parity vectors)
 *     -> Chunker/StreamingCoordinator.plan (first-chunk fast path)
 *     -> SyllableTableG2p (byte-parity with sea-g2p) behind an
 *        LRU artifact cache (re-reads cost 0 render)
 *     -> ModelStore acquire/release (safe delete-while-speaking)
 *     -> Synthesizer (ONNX, phase 3.2) -> pcm
 *
 * Until the ONNX synthesizer lands, the last stage reports
 * TextToSpeech.ERROR_SYNTHESIS after the full pipeline has run — no
 * placeholder audio (see synth/Synthesizer.kt).
 */
class VinextVoiceService : TextToSpeechService() {

    private lateinit var registry: VoiceRegistry
    private lateinit var pronunciation: Pronunciation
    private lateinit var g2p: SyllableTableG2p
    private lateinit var store: ModelStore
    private lateinit var phonemeCache: LruArtifactCache
    private lateinit var coordinator: StreamingCoordinator
    private val g2pExecutor = Executors.newFixedThreadPool(2)
    private val timer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor()

    private data class Pending(
        val text: String,
        val callback: SynthesisCallback,
        val voiceName: String?,
        val rate: Float,
        val pitch: Float,
        val localeTag: String,
    )

    private val pendingLock = Any()
    private val pending = ArrayDeque<Pending>()
    private var timerArmed = false

    private val buffer = UtteranceBuffer(
        windowMs = 150,
        maxHoldMs = 300,
        clock = { SystemClock.uptimeMillis() },
    )

    override fun onCreate() {
        super.onCreate()
        registry = VoiceRegistry.fromAssets(this)
        pronunciation = Pronunciation.fromAssets(this)
        g2p = SyllableTableG2p.fromAssets(this)
        store = ModelStore(File(filesDir, "models"))
        phonemeCache = LruArtifactCache(File(cacheDir, "phonemes"), 8L * 1024 * 1024)
        coordinator = StreamingCoordinator(
            render = { text -> g2p.convert(text).toByteArray(Charsets.UTF_8) },
            cache = phonemeCache,
            executor = g2pExecutor,
        )
        Log.i(TAG, "registry loaded: ${registry.voices.size} voices, " +
            "pron ${pronunciation.size} terms, g2p cache ${phonemeCache.size()}")
    }

    override fun onDestroy() {
        timer.shutdownNow()
        g2pExecutor.shutdownNow()
        coordinator.shutdown()
        super.onDestroy()
    }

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
        if (registry.voices.any { Router.fold(it.lang) == Router.fold(tag) }) {
            return TextToSpeech.LANG_AVAILABLE
        }
        if (registry.langMatches(tag)) return TextToSpeech.LANG_COUNTRY_AVAILABLE
        return TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int =
        supportLevel(tagOf(lang, country, variant))

    /** Pre-API-18 query only; the engine's default language is Vietnamese. */
    override fun onGetLanguage(): Array<String> = arrayOf("vie", "VNM", "")

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        supportLevel(tagOf(lang, country, variant))

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        Router.defaultVoiceName(registry.jsonForRouting(), tagOf(lang, country, variant))

    // ----------------------------------------------------------- voice listing

    override fun onGetVoices(): List<Voice> = registry.androidVoices()

    override fun onIsValidVoiceName(voiceName: String?): Int =
        if (voiceName != null && registry.byId(voiceName) != null) {
            TextToSpeech.SUCCESS
        } else {
            TextToSpeech.ERROR
        }

    override fun onLoadVoice(voiceName: String?): Int {
        if (voiceName == null || registry.byId(voiceName) == null) {
            return TextToSpeech.ERROR
        }
        Log.i(TAG, "voice loaded: $voiceName")
        return TextToSpeech.SUCCESS
    }

    // --------------------------------------------------------------- synthesis

    @Suppress("DEPRECATION")
    private fun textOf(request: SynthesisRequest): String =
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            request.charSequenceText?.toString().orEmpty()
        } else {
            request.text.orEmpty()
        }

    /** API-safe: rates arrive as float/int depending on platform version. */
    private fun rateOf(request: SynthesisRequest): Float =
        try {
            request.speechRate.toFloat()
        } catch (t: Throwable) {
            1.0f
        }

    private fun pitchOf(request: SynthesisRequest): Float =
        try {
            request.pitch.toFloat()
        } catch (t: Throwable) {
            1.0f
        }

    override fun onSynthesizeText(request: SynthesisRequest?, requestCallback: SynthesisCallback?) {
        val callback = requestCallback ?: return
        if (request == null) {
            callback.error(TextToSpeech.ERROR_SYNTHESIS)
            return
        }
        val pendingItem = Pending(
            text = textOf(request),
            callback = callback,
            voiceName = request.voiceName?.takeIf { it.isNotEmpty() },
            rate = rateOf(request),
            pitch = pitchOf(request),
            localeTag = tagOf(request.language, request.country, request.variant),
        )

        val decision = synchronized(pendingLock) {
            pending.addLast(pendingItem)
            buffer.submit(pendingItem.text)
        }
        actOn(decision)
    }

    private fun actOn(decision: UtteranceBuffer.Decision) {
        when (decision) {
            is UtteranceBuffer.Decision.Hold -> synchronized(pendingLock) {
                if (!timerArmed) {
                    timerArmed = true
                    timer.schedule({
                        synchronized(pendingLock) { timerArmed = false }
                        actOn(buffer.onTimer())
                    }, decision.retryInMs, TimeUnit.MILLISECONDS)
                }
            }
            is UtteranceBuffer.Decision.Flush -> drain(decision.texts.size)
        }
    }

    /** Deliver `count` buffered utterances back-to-back (zero gap). */
    private fun drain(count: Int) {
        val batch = synchronized(pendingLock) {
            val n = minOf(count, pending.size)
            (0 until n).map { pending.removeFirst() }
        }
        for (item in batch) {
            try {
                synthOne(item)
            } catch (t: Throwable) {
                Log.e(TAG, "synthesis pipeline failed", t)
                item.callback.error(TextToSpeech.ERROR_SYNTHESIS)
            }
        }
    }

    override fun onStop() {
        val dropped = synchronized(pendingLock) {
            buffer.flush()
            val all = pending.toList()
            pending.clear()
            all
        }
        for (item in dropped) {
            item.callback.error(TextToSpeech.ERROR_SYNTHESIS)
        }
        if (dropped.isNotEmpty()) Log.i(TAG, "stopped: dropped ${dropped.size} queued")
    }

    // -------------------------------------------------------- gear switching

    private fun currentMode(): EngineMode {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
        return EngineMode.fromPref(prefs.getString(MainActivity.PREF_MODE, null))
    }

    private fun batteryPct(): Int? {
        val bm = getSystemService(BATTERY_SERVICE) as? android.os.BatteryManager
        val pct = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        return if (pct in 0..100) pct else null
    }

    private fun powerSaveOn(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        return pm?.isPowerSaveMode == true
    }

    private fun chosenTier(): BatteryPolicy.Tier =
        BatteryPolicy.choose(currentMode(), batteryPct(), powerSaveOn())

    // ------------------------------------------------------------ one request

    private fun synthOne(item: Pending) {
        // 1) pronunciation expansion before anything else sees the text
        val expanded = pronunciation.expand(item.text)

        // 2) gear: AUTO drops to Nano under <20% battery / battery saver —
        //    unless the caller pinned a specific voice (their choice wins).
        val tier = chosenTier()
        val engineFilter = if (item.voiceName != null) {
            null
        } else {
            when (tier) {
                BatteryPolicy.Tier.TURBO -> "vieneu-turbo"
                BatteryPolicy.Tier.NANO -> "vieneu-nano"
            }
        }

        // 3) voice resolution
        val entry = if (item.voiceName != null) {
            registry.byId(item.voiceName)
        } else {
            val lang = item.localeTag.ifEmpty { "vi" }
            try {
                RegistryVoice.fromJson(
                    Router.pickVoice(registry.jsonForRouting(), lang, engine = engineFilter),
                )
            } catch (_: LookupError) {
                try {
                    RegistryVoice.fromJson(Router.pickVoice(registry.jsonForRouting(), lang))
                } catch (_: LookupError) {
                    null
                }
            }
        }
        if (entry == null) {
            Log.w(TAG, "no voice for locale=${item.localeTag} tier=$tier")
            item.callback.error(TextToSpeech.ERROR_SYNTHESIS)
            return
        }
        Log.i(TAG, "voice=${entry.id} tier=$tier " +
            BatteryPolicy.reason(currentMode(), batteryPct(), powerSaveOn()))

        // 4) ModelStore session (disaster #2: delete waits on this release)
        val acquired = store.acquire(entry.engine)
        try {
            // 5) code-switch segmentation
            val segments = LanguageSegmenter.split(expanded)

            // 6) chunk (first-chunk fast plan) + G2P per segment, behind
            //    the LRU cache so re-reading a passage costs 0 render
            var phonemeChars = 0
            var chunkCount = 0
            for (span in segments) {
                val segG2p: G2p = G2pFactory.forLanguage(this, span.lang) ?: run {
                    Log.w(TAG, "no G2P bundled for ${span.lang} — using vi table " +
                        "(build with -PwithEspeakNg for espeak)")
                    g2p
                }
                for (chunk in coordinator.plan(span.text)) {
                    chunkCount++
                    val key = "${entry.id}|${item.rate}|${item.pitch}|${span.lang}|$chunk"
                    val bytes = phonemeCache.get(key)
                        ?: segG2p.convert(chunk).toByteArray(Charsets.UTF_8)
                            .also { phonemeCache.put(key, it) }
                    phonemeChars += bytes.size
                }
            }

            Log.i(
                TAG,
                "pipeline ok: segs=${segments.size} chunks=$chunkCount " +
                    "phonemeChars=$phonemeChars cache=${phonemeCache.size()}" +
                    " (synthesis = phase 3.2, ONNX)",
            )
        } finally {
            if (acquired) store.release(entry.engine)
        }

        // 7) PCM synthesis is phase 3.2 — honest failure, never fake audio.
        item.callback.error(TextToSpeech.ERROR_SYNTHESIS)
    }

    companion object {
        private const val TAG = "VinextVoice"
    }
}
