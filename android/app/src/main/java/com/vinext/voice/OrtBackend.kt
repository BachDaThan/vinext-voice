package com.vinext.voice

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession

/**
 * ONNX Runtime backend configuration — NNAPI (NPU) with transparent CPU
 * fallback, INT8-ready session setup. Used by the phase-3.2 ONNX
 * synthesizer (VieNeu/Kokoro); the provider-selection policy is unit-tested
 * TODAY (OrtBackendTest) because it is pure logic.
 *
 * Disaster #3 (device without NNAPI/NPU): [select] + [sessionOptions] —
 * NNAPI registration is attempted first; on ANY failure (no NNAPI build,
 * unsupported ops, missing driver) we fall back to plain CPU options.
 * The `addNnapi()` default already enables the NNAPI CPU fallback flag on
 * device side, so a partial-NNAPI graph degrades per-op instead of
 * throwing. Nothing here can crash the app: every failure path returns
 * working CPU options.
 *
 * INT8: quantized graphs (ViNeu Nano int8, post-training-quantized
 * Kokoro) load unchanged — ORT selects kernels by tensor type, no flags.
 * `setOptimizationLevel(ALL_OPT)` lets ORT fuse/transform the graph once at
 * load (amortized; not in a render loop).
 *
 * License: onnxruntime-android is MIT (LICENSES.md §4).
 */
object OrtBackend {

    enum class Provider { NNAPI, CPU }

    /**
     * Pure provider decision — [nnapiAvailable] comes from the actual
     * attempt in [sessionOptions] (or a probe), [forceCpu] from debug
     * settings. NNAPI is preferred when possible (NPU = lower latency and
     * less battery than spinning the CPU cores).
     */
    fun select(nnapiAvailable: Boolean, forceCpu: Boolean = false): Provider =
        when {
            forceCpu -> Provider.CPU
            nnapiAvailable -> Provider.NNAPI
            else -> Provider.CPU
        }

    data class SessionConfig(
        val provider: Provider,
        val intraOpThreads: Int,
    )

    /** Default policy for the current device state. */
    fun configFor(forceCpu: Boolean = false, threads: Int = 2): SessionConfig =
        SessionConfig(select(nnapiAvailable = probeNnapi(), forceCpu = forceCpu),
                     threads)

    /** Cheap probe: can this runtime register NNAPI at all? */
    fun probeNnapi(): Boolean = try {
        OrtEnvironment.getEnvironment() // process-wide singleton — never close it here
        val opts = OrtSession.SessionOptions()
        opts.use { it.addNnapi() } // SessionOptions is AutoCloseable
        true
    } catch (t: Throwable) {
        // No NNAPI build, unsupported device, missing driver — any of these
        // is a legitimate "not available", never a crash (disaster #3).
        false
    }

    /**
     * Build session options for [provider]; if NNAPI setup throws for any
     * reason we return working CPU options instead (never propagate).
     */
    fun sessionOptions(provider: Provider, intraOpThreads: Int = 2): OrtSession.SessionOptions {
        val opts = OrtSession.SessionOptions()
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setIntraOpNumThreads(intraOpThreads)
        if (provider == Provider.NNAPI) {
            try {
                opts.addNnapi()
            } catch (t: Throwable) {
                // disaster #3: silent degrade to the CPU options already set
                return opts
            }
        }
        return opts
    }
}
