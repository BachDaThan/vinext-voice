package com.vinext.voice.synth

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Build
import com.vinext.voice.OrtBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer

/** What the ONNX Runtime graphs of all engines share. */
internal object OrtSupport {

    private val env: OrtEnvironment get() = OrtEnvironment.getEnvironment()

    /** A session and the options that created it. ONNX Runtime Java requires
     *  the options to remain alive until this session is closed. */
    internal class Session internal constructor(
        private val delegate: OrtSession,
        private val options: OrtSession.SessionOptions,
    ) : AutoCloseable {
        @Volatile
        private var closed = false

        fun run(inputs: Map<String, OnnxTensorLike>): OrtSession.Result {
            check(!closed) { "ORT session was closed" }
            return delegate.run(inputs)
        }

        override fun close() {
            val first = synchronized(this) {
                if (closed) false else {
                    closed = true
                    true
                }
            }
            if (first) {
                try {
                    delegate.close()
                } finally {
                    options.close()
                }
            }
        }
    }

    fun createSession(
        path: String,
        threads: Int,
        quantized: Boolean = false,
        useXnnpack: Boolean = false,
        fp16: Boolean = false,
    ): Session = create(threads, quantized, useXnnpack, fp16) { options ->
        env.createSession(path, options)
    }

    fun createSession(
        model: ByteArray,
        threads: Int,
        quantized: Boolean = false,
        useXnnpack: Boolean = false,
        fp16: Boolean = false,
    ): Session = create(threads, quantized, useXnnpack, fp16) { options ->
        env.createSession(model, options)
    }

    /** Try accelerated providers in policy order, then plain CPU. A Java
     *  exception from an unsupported provider is not allowed to take down
     *  synthesis. Native process aborts cannot be caught; XNNPACK therefore
     *  remains an explicit opt-in rather than a default. */
    private fun create(
        threads: Int,
        quantized: Boolean,
        useXnnpack: Boolean,
        fp16: Boolean,
        open: (OrtSession.SessionOptions) -> OrtSession,
    ): Session {
        val apiLevel = try {
            Build.VERSION.SDK_INT
        } catch (_: Throwable) {
            0 // desktop JVM parity tests have no Android SDK implementation
        }
        val abis = try {
            Build.SUPPORTED_ABIS.toList()
        } catch (_: Throwable) {
            emptyList()
        }
        var last: Throwable? = null
        for (provider in OrtBackend.providersFor(apiLevel, abis, quantized, useXnnpack)) {
            var options: OrtSession.SessionOptions? = null
            try {
                val createdOptions = OrtBackend.sessionOptions(provider, threads, fp16)
                options = createdOptions
                val session = open(createdOptions)
                return Session(session, createdOptions)
            } catch (t: Throwable) {
                if (isFatal(t)) throw t
                if (t is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw t
                }
                last = t
                runCatching { options?.close() }
            }
        }
        throw last ?: IllegalStateException("no ONNX Runtime execution provider")
    }

    private fun isFatal(t: Throwable): Boolean = t is VirtualMachineError || t is ThreadDeath

    /** Direct buffers: ONNX Runtime then reads them without another copy. */
    fun floats(data: FloatArray, vararg shape: Long): OnnxTensor {
        val buf = direct(data.size).asFloatBuffer()
        buf.put(data)
        buf.rewind()
        return OnnxTensor.createTensor(env, buf, shape)
    }

    fun ints(data: IntArray, vararg shape: Long): OnnxTensor {
        val buf = direct(data.size).asIntBuffer()
        buf.put(data)
        buf.rewind()
        return OnnxTensor.createTensor(env, buf, shape)
    }

    fun longs(data: LongArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

    private fun direct(values: Int) =
        ByteBuffer.allocateDirect(values * 4).order(ByteOrder.nativeOrder())
}

internal fun OnnxTensor.toFloats(): FloatArray {
    val buf = floatBuffer
    return FloatArray(buf.remaining()).also { buf.get(it) }
}

/** `Result.get(name)` returns an Optional, which Android 5 and 6 do not have. */
internal fun OrtSession.Result.tensor(name: String): OnnxTensor =
    first { it.key == name }.value as OnnxTensor
