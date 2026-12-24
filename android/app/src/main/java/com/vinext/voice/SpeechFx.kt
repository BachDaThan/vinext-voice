package com.vinext.voice

import com.vinext.voice.synth.VoiceDsp
import java.util.Locale

/**
 * Effects another app can put on a single utterance, on top of the voice's own
 * colour: `params.putString("fx", "reverb")`, or several, "reverb,bright".
 * docs/ANDROID_TTS.md shows the calling side.
 */
enum class SpeechFx {
    /** An inner thought, a hall. */
    REVERB,

    /** A phone or a radio. */
    RADIO,

    /** Clearer, closer. */
    BRIGHT;

    private fun over(dsp: VoiceDsp): VoiceDsp = when (this) {
        REVERB -> dsp.copy(reverbMix = maxOf(dsp.reverbMix, REVERB_MIX))
        RADIO -> dsp.copy(radio = true)
        BRIGHT -> dsp.copy(brightnessDb = minOf(dsp.brightnessDb + BRIGHT_DB, VoiceDsp.MAX_BRIGHTNESS_DB))
    }

    companion object {
        /**
         * The second name is for the HashMap version of `speak()`: Android only
         * passes on keys that begin with the package of the engine.
         */
        val PARAMS = listOf("fx", "com.vinext.voice:fx")

        private const val REVERB_MIX = 0.30
        private const val BRIGHT_DB = 3.0
        private val SEPARATOR = Regex("[^a-z]+")

        /** What the request asks for; [param] reads one of its parameters. */
        fun of(param: (String) -> String?): Set<SpeechFx> =
            parse(PARAMS.firstNotNullOfOrNull(param))

        /** Unknown names are skipped: better a plain voice than none. */
        fun parse(value: String?): Set<SpeechFx> {
            val names = value.orEmpty().take(100).lowercase(Locale.ROOT).split(SEPARATOR)
            return entries.filterTo(LinkedHashSet()) { it.name.lowercase(Locale.ROOT) in names }
        }

        fun apply(fx: Set<SpeechFx>, voice: SpeechVoice): SpeechVoice =
            if (fx.isEmpty()) voice
            else SpeechVoice(voice.entry, fx.fold(voice.dsp) { dsp, one -> one.over(dsp) })
    }
}
