package com.vinext.voice.g2p

import java.io.File

/**
 * espeak-ng G2P for Kokoro's non-English languages — available ONLY when the
 * APK is built with `-PwithEspeakNg` (flavor `espeak`), which compiles
 * src/espeak/cpp/espeak_ng_jni.cpp against vendored espeak-ng (GPL-3).
 *
 * License boundary: espeak-ng is GPL-3 and is therefore never bundled in the
 * default `plain` flavor — the plain APK contains zero native libraries.
 * See LICENSES.md.
 *
 * The Kotlin class itself compiles in every flavor (the `external fun`s are
 * just declarations); [convert] fails fast with an actionable message when
 * the native library is absent, and [BuildConfig.WITH_ESPEAK] tells callers
 * which world they are in.
 */
object EspeakNgG2p : G2p {

    private var loadError: Throwable? = null

    init {
        try {
            System.loadLibrary("vinext_espeak")
        } catch (t: Throwable) {
            loadError = t
        }
    }

    /**
     * Initialize the espeak-ng engine.
     *
     * @param dataDirPath directory that CONTAINS `espeak-ng-data/` (the
     *   espeak-ng data folder must be provisioned — see android/README.md).
     * @return true on success.
     */
    fun ensureReady(dataDirPath: String): Boolean {
        loadError?.let { return false }
        return nativeInit(dataDirPath) != 0
    }

    override fun convert(text: String): String {
        val err = loadError
        if (err != null) {
            throw IllegalStateException(
                "espeak-ng native library not bundled: build with " +
                    "-PwithEspeakNg (flavor espeak) to enable non-Vietnamese " +
                    "G2P (Kokoro); the default plain flavor ships no .so files",
                err,
            )
        }
        return nativePhonemize(text)
    }

    /** Select an espeak-ng voice by name (e.g. "en-us", "ja", "cmn"). */
    fun setVoice(voiceName: String): Boolean =
        loadError == null && nativeSetVoice(voiceName) != 0

    fun shutdown() {
        if (loadError == null) nativeShutdown()
    }

    private external fun nativeInit(dataDirPath: String): Int
    private external fun nativeSetVoice(voiceName: String): Int
    private external fun nativePhonemize(text: String): String
    private external fun nativeShutdown()
}
