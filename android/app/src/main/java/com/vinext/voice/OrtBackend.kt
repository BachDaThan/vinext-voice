package com.vinext.voice

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import java.util.EnumSet

/** ONNX Runtime execution-provider policy and session-options factory.
 *
 * CPU is always the last resort. NNAPI is considered only on Android 8.1+
 * (API 27) ARM devices and only for the quantized graphs for which it is a
 * reasonable candidate. XNNPACK is available as an explicit opt-in for
 * floating-point graphs; it is not enabled blindly because it has its own
 * thread pool and some native failures cannot be caught by Java.
 *
 * ARM NEON is used by ONNX Runtime's ARM CPU/XNNPACK kernels; there is no
 * separate, unsupported "Neon" Java switch to invent here.
 */
object OrtBackend {

    enum class Provider { NNAPI, XNNPACK, CPU }

    /** Pure provider decision retained for callers that only need NNAPI vs
     *  CPU. [sessionOptions] performs the actual registration attempt. */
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

    fun configFor(forceCpu: Boolean = false, threads: Int = 2): SessionConfig =
        SessionConfig(select(nnapiAvailable = probeNnapi(), forceCpu = forceCpu), threads)

    /** Cheap probe: can this runtime register NNAPI at all? Never closes the
     *  process-wide environment, and never lets a missing driver escape. */
    fun probeNnapi(): Boolean = try {
        OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { it.addNnapi() }
        true
    } catch (t: Throwable) {
        if (isFatal(t)) throw t
        false
    }

    /**
     * Candidate order for one graph. Quantized graphs start with NNAPI when
     * supported; floating-point graphs stay on CPU unless [useXnnpack] is
     * explicitly requested. CPU is always present exactly once at the end.
     */
    fun providersFor(
        apiLevel: Int,
        abis: List<String>,
        quantized: Boolean,
        useXnnpack: Boolean = false,
    ): List<Provider> {
        val arm = abis.any { it.startsWith("arm") }
        val arm64 = abis.any { it == "arm64-v8a" }
        val result = ArrayList<Provider>()
        if (useXnnpack && !quantized && arm64) result += Provider.XNNPACK
        if (apiLevel >= 27 && arm && (quantized || useXnnpack)) result += Provider.NNAPI
        result += Provider.CPU
        return result.distinct()
    }

    private fun cpuOptions(threads: Int): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            // Short inference bursts should not leave workers spinning.
            addConfigEntry("session.intra_op.allow_spinning", "0")
        }

    /** Build options for [provider]. Registration failure returns fresh CPU
     *  options; [OrtSupport.createSession] can then try the next candidate. */
    fun sessionOptions(
        provider: Provider,
        intraOpThreads: Int = 2,
        fp16: Boolean = false,
    ): OrtSession.SessionOptions {
        val threads = intraOpThreads.coerceAtLeast(1)
        if (provider == Provider.CPU) return cpuOptions(threads)
        val opts = cpuOptions(threads)
        return try {
            when (provider) {
                Provider.NNAPI -> {
                    val flags = if (fp16) {
                        EnumSet.of(NNAPIFlags.USE_FP16)
                    } else {
                        EnumSet.noneOf(NNAPIFlags::class.java)
                    }
                    opts.addNnapi(flags)
                }
                Provider.XNNPACK -> {
                    // XNNPACK has a separate pool. Keep ORT's pool at one and
                    // put the adaptive budget in XNNPACK's own option.
                    opts.setIntraOpNumThreads(1)
                    opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
                Provider.CPU -> Unit
            }
            opts
        } catch (t: Throwable) {
            if (isFatal(t)) throw t
            if (t is InterruptedException) {
                Thread.currentThread().interrupt()
                throw t
            }
            runCatching { opts.close() }
            cpuOptions(threads)
        }
    }

    private fun isFatal(t: Throwable): Boolean = t is VirtualMachineError || t is ThreadDeath
}
