package com.vinext.voice

import java.io.File

/**
 * Bridge to `libvinext_voice_sdk.so` (ViNext v11.0 voice SDK, MIT — vendored
 * under `android/app/src/main/cpp/`, built only with `-PwithNativeCore`).
 *
 * The plain flavor ships no native code, so every entry point here is
 * optional: [available] is false unless the library loaded, and callers fall
 * back to the pure-Kotlin implementations (which is also what JVM unit tests
 * exercise — there is no .so on the desktop). This mirrors the espeak-ng
 * flavor rule; a missing library is never a crash and never a silent
 * behaviour change beyond the documented native/Kotlin differences.
 *
 * Native kernels used: Vietnamese normalize + chunk (<=120 codepoints),
 * narrative router (HDC character identity), streaming FX (reverb/radio),
 * thermal governor PID, STFT tone-color transfer, and the v11.0 VeriCode
 * certificate verifier behind Data-Only OTA ([verifyPatchSignature]).
 */
object NativeVoiceCore {

    @Volatile
    private var loadError: Throwable? = null

    /** True when libvinext_voice_sdk.so loaded. Checked once, then cached. */
    val available: Boolean by lazy {
        try {
            System.loadLibrary("vinext_voice_sdk")
            true
        } catch (t: Throwable) {
            loadError = t
            false
        }
    }

    /** Packed (major shl 16) or 0 when unavailable; 11<<16|0 for SDK 11.0. */
    fun version(): Int = if (available) nativeVersion() else 0

    /** Native Vietnamese normalization, or null (caller uses Kotlin). */
    fun normalize(text: String): String? {
        if (!available || text.isEmpty()) return null
        return try {
            nativeNormalize(text)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Normalize natively and cut into chunks of at most [maxCodePoints]
     * scalars, or null. SpeechEngine uses this ONLY to slice very long
     * inputs (reader chapters) before the parity-tested Kotlin pipeline
     * normalizes each slice — the native normalizer is a subset of
     * [ViNormalizer] (verified on host: scripts/host_test_voice_sdk.sh),
     * so it must never replace it for ordinary utterances.
     */
    fun normalizeChunks(text: String, maxCodePoints: Int = 120): List<String>? {
        if (!available || text.isEmpty()) return null
        return try {
            nativeNormalizeChunks(text, maxCodePoints)?.toList()
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ router

    /** One narrative segment as reported by the native HDC router. */
    class RoutedSegment(val kind: Int, val characterId: Int, val voicePack: Int, val text: String)

    @Volatile
    private var routerHandle: Long = 0L

    private fun router(): Long {
        if (routerHandle == 0L) {
            synchronized(this) {
                if (routerHandle == 0L) routerHandle = nativeRouterCreate()
            }
        }
        return routerHandle
    }

    /** Segments of [text] with stable character ids across calls, or null. */
    fun route(text: String): List<RoutedSegment>? {
        if (!available || text.isEmpty()) return null
        val handle = router()
        if (handle == 0L) return null
        return try {
            nativeRouterRoute(handle, text)?.mapNotNull { encoded ->
                // kind \u0001 characterId \u0001 voicePack \u0001 text
                val parts = encoded.split('\u0001', limit = 4)
                if (parts.size < 4) null else RoutedSegment(
                    parts[0].toIntOrNull() ?: return@mapNotNull null,
                    parts[1].toIntOrNull() ?: -1,
                    parts[2].toIntOrNull() ?: -1,
                    parts[3],
                )
            }
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ streaming FX

    /** A stateful native FX session; [process] keeps state between blocks. */
    class NativeFxSession internal constructor(private var handle: Long) : AutoCloseable {
        /** 16-bit PCM in, coloured 16-bit PCM out (same block, state kept). */
        fun process(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset): ByteArray? {
            if (handle == 0L) return null
            return try {
                nativeFxProcess(handle, pcm, offset, length)
            } catch (t: Throwable) {
                null
            }
        }

        /** Drain the reverb/radio tail; empty array when fully drained. */
        fun flush(): ByteArray {
            if (handle == 0L) return ByteArray(0)
            return try {
                nativeFxFlush(handle) ?: ByteArray(0)
            } catch (t: Throwable) {
                ByteArray(0)
            }
        }

        override fun close() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                try {
                    nativeFxDestroy(h)
                } catch (_: Throwable) {
                    // Slot generation makes a double-destroy harmless anyway.
                }
            }
        }
    }

    /** Open a native FX session, or null when unavailable/no slots. */
    fun fxSession(sampleRate: Int, reverbMix: Float, radio: Boolean, radioDrive: Float = 1.8f): NativeFxSession? {
        if (!available) return null
        return try {
            val h = nativeFxCreate(sampleRate, reverbMix, radio, radioDrive)
            if (h == 0L) null else NativeFxSession(h)
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ governor

    /** A stateful native thermal governor (PID, fails conservative). */
    class NativeGovernor internal constructor(private var handle: Long) : AutoCloseable {
        private val result = IntArray(4)

        /** (threads, cooldownMs, throttled, frequencyScale) or conservative. */
        fun update(tempC: Double, pct: Double, dtSec: Double): ThermalGovernor.Decision {
            if (handle == 0L) return ThermalGovernor.CONSERVATIVE
            return try {
                val rc = nativeThermalUpdate(handle, tempC, pct, dtSec, result)
                if (rc != 0 && rc != 1) {
                    ThermalGovernor.CONSERVATIVE
                } else {
                    ThermalGovernor.Decision(
                        threads = result[0].coerceIn(1, 8),
                        cooldownMs = result[1].coerceIn(0, 1000),
                        throttled = result[2] != 0,
                        frequencyScale = java.lang.Float.intBitsToFloat(result[3]).coerceIn(0.125f, 1f),
                    )
                }
            } catch (t: Throwable) {
                ThermalGovernor.CONSERVATIVE
            }
        }

        override fun close() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                try {
                    nativeThermalDestroy(h)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** Open a native governor targeting [targetTempC] (default 39), or null. */
    fun governor(targetTempC: Double = 39.0): NativeGovernor? {
        if (!available) return null
        return try {
            val h = nativeThermalCreate(targetTempC)
            if (h == 0L) null else NativeGovernor(h)
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ tone color

    /**
     * Anime tone-color transfer: recolor [targetPcm16] toward the spectral
     * envelope of a 3–8 s reference clip (same sample rate). Returns null
     * when native is unavailable or the transfer fails — caller then keeps
     * the original audio (never silence, never a stub sound).
     * Single static workspace in JNI: callers must serialize (synchronized
     * here is enough for the one render thread that uses it).
     */
    fun toneColorTransfer(referencePcm16: ByteArray, targetPcm16: ByteArray, sampleRate: Int, strength: Float): ByteArray? {
        if (!available || referencePcm16.isEmpty() || targetPcm16.isEmpty()) return null
        return try {
            synchronized(this) {
                nativeToneColorTransfer(referencePcm16, targetPcm16, sampleRate, strength)
            }
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------- v11.0 gate + VeriCode

    /**
     * Single-gate accounting of the C bridge. Every Java_* entry validates its
     * arguments once (pointer, bounds, epoch) in `vxs_gate_enter`; these
     * counters prove the gate is live in field logs. (0, 0) when the library
     * is not loaded — the gate then does not exist at all, which is not an
     * error: the plain flavor ships Kotlin-only.
     */
    fun gateStats(): Pair<Long, Long> {
        if (!available) return 0L to 0L
        return try {
            nativeGateAccepted() to nativeGateRejected()
        } catch (t: Throwable) {
            0L to 0L
        }
    }

    /** Start a new gate epoch (new process session) and reset the counters. */
    fun gateReset() {
        if (!available) return
        try {
            nativeGateReset()
        } catch (_: Throwable) {
            // Nothing to reset when the library is absent.
        }
    }

    /** Result of a `.vndelta` signature check. */
    enum class PatchVerdict {
        /** Certificate is valid for this payload and key. */
        VALID,

        /** Tampered payload, wrong key, or a broken signature. */
        INVALID,

        /** Native core unavailable or the certificate itself is malformed. */
        UNAVAILABLE,
    }

    /**
     * Verify `payload || certificate` (FIPS 205 SLH-DSA-SHAKE-128f) through the
     * ViNext core. [publicKey] is the 32-byte `pk_seed || pk_root` pinned in
     * BuildConfig. Anything but [PatchVerdict.VALID] must be treated as "do not
     * install" by [OtaContentUpdater] — this method never fails open.
     */
    fun verifyPatchSignature(payload: ByteArray, cert: ByteArray, publicKey: ByteArray): PatchVerdict {
        if (!available || payload.isEmpty() || cert.isEmpty() || publicKey.size != 32) {
            return PatchVerdict.UNAVAILABLE
        }
        return try {
            when (nativeVerifyCert(payload, cert, publicKey)) {
                1 -> PatchVerdict.VALID
                0 -> PatchVerdict.INVALID
                else -> PatchVerdict.UNAVAILABLE
            }
        } catch (t: Throwable) {
            PatchVerdict.UNAVAILABLE
        }
    }

    /** WAV reference clips the tone-color picker accepts (see AnimeToneColor). */
    fun refClipFile(dir: File): File = File(dir, "anime_ref.wav")

    private external fun nativeVersion(): Int
    private external fun nativeGateAccepted(): Long
    private external fun nativeGateRejected(): Long
    private external fun nativeGateReset()
    private external fun nativeVerifyCert(payload: ByteArray, cert: ByteArray, publicKey: ByteArray): Int
    private external fun nativeNormalize(text: String): String?
    private external fun nativeNormalizeChunks(text: String, maxCodePoints: Int): Array<String>?
    private external fun nativeRouterCreate(): Long
    private external fun nativeRouterDestroy(handle: Long)
    private external fun nativeRouterRoute(handle: Long, text: String): Array<String>?
    private external fun nativeFxCreate(sampleRate: Int, reverbMix: Float, radio: Boolean, radioDrive: Float): Long
    private external fun nativeFxDestroy(handle: Long)
    private external fun nativeFxProcess(handle: Long, pcm: ByteArray, offset: Int, length: Int): ByteArray?
    private external fun nativeFxFlush(handle: Long): ByteArray?
    private external fun nativeThermalCreate(targetTempC: Double): Long
    private external fun nativeThermalDestroy(handle: Long)
    private external fun nativeThermalUpdate(handle: Long, tempC: Double, pct: Double, dtSec: Double, result: IntArray): Int
    private external fun nativeToneColorTransfer(referencePcm: ByteArray, targetPcm: ByteArray, sampleRate: Int, strength: Float): ByteArray?
}
