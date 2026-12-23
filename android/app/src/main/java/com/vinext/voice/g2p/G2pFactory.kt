package com.vinext.voice.g2p

import android.content.Context
import com.vinext.voice.BuildConfig
import com.vinext.voice.Router

/**
 * Pick the G2P front end for a language.
 *
 * - Vietnamese: always the generated lookup table (no native code, works in
 *   every flavor).
 * - Other languages: espeak-ng, which exists only in the `espeak` flavor
 *   (`-PwithEspeakNg`). In the default flavor this returns null — the caller
 *   reports ERROR_SYNTHESIS with an honest message instead of crashing on a
 *   missing .so (requirement: builds and runs never fail on native libs).
 */
object G2pFactory {

    fun forLanguage(context: Context, lang: String): G2p? = when {
        Router.fold(lang).startsWith("vi") -> SyllableTableG2p.fromAssets(context)
        BuildConfig.WITH_ESPEAK -> EspeakNgG2p
        else -> null
    }
}
