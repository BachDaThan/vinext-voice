package com.vinext.voice.synth

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Build
import com.vinext.voice.BoundedBufferPool
import com.vinext.voice.BufferLease
import com.vinext.voice.OrtBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What the ONNX Runtime graphs of all engines share. */
internal object OrtSupport {

    private val env: OrtEnvironment get() = OrtEnvironment.getEnvironment()

    /** Direct input storage is reused only after its OnnxTensor is closed. */
    private val tensorBuffers = BoundedBufferPool<ByteBuffer>(
        create = { ByteBuffer.allocateDirect(it).order(ByteOrder.nativeOrder()) },
        capacity = { it.capacity() },
        maxBuffers = 6,
        maxBytes = 8L * 1024 * 1024,
        maxBufferBytes = 4L * 1024 * 1024,
    )

    /** A session and the options that created it. ONNX Runtime Java requires
     *  the options to remain alive until this session is closed. */
    internal class Session internal constructor(
        private val delegate: OrtSession,
        private val options: OrtSession.SessionOptions,
    ) : AutoCloseable {
        @Volatile
        private var closed = false

        /**
         * One reusable RunOptions for this session. Runs are serialized by
         * [run]'s monitor, so a single instance is safe — and it is the
         * handle [terminateActive] flips to abort the in-flight native call
         * (QUEUE_FLUSH must not wait for a whole-chunk inference).
         */
        private val runOptions = OrtSession.RunOptions()

        /** Stable action identity registered with [gate] for every run. */
        private val terminateAction: () -> Unit = { runOptions.setTerminate(true) }

        /**
         * The in-flight run's terminate handle, published lock-free so a
         * Binder thread can abort inference immediately. (Field log,
         * Galaxy A71: the old @Synchronized terminateActive contended with
         * run()'s monitor for ~730 ms — the whole in-flight inference —
         * on every stop/chapter switch.)
         */
        private val gate = ActiveRunGate()

        @Synchronized
        fun run(inputs: Map<String, OnnxTensorLike>): OrtSession.Result {
            check(!closed) { "ORT session was closed" }
            runOptions.setTerminate(false)
            gate.begin(terminateAction)
            try {
                return delegate.run(inputs, runOptions)
            } finally {
                gate.end(terminateAction)
            }
        }

        /**
         * Ask the in-flight native run (if any) to stop at its next check.
         * Deliberately NOT synchronized: it must never wait for [run]'s
         * monitor, which the rendering thread holds for the whole
         * inference. [ActiveRunGate] publishes the action atomically.
         */
        fun terminateActive() = gate.terminateNow()

        /** Graph input names, so an engine can adapt to two piper builds. */
        fun hasInput(name: String): Boolean = delegate.inputNames.contains(name)

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            gate.end(terminateAction)
            try {
                delegate.close()
                runOptions.close()
            } finally {
                options.close()
            }
        }
    }

    /** Owns both a native tensor and the direct buffer backing its input. */
    internal class TensorInput internal constructor(
        val tensor: OnnxTensor,
        private val lease: BufferLease<ByteBuffer>,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                tensor.close()
            } finally {
                // The buffer becomes reusable only after ORT releases it.
                lease.close()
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

    /**
     * Pooled direct float input. The returned lease must be closed after the
     * synchronous session run; do not reuse its backing buffer while ORT can
     * still reference the tensor.
     */
    fun floatsReusable(data: FloatArray, vararg shape: Long): TensorInput {
        val lease = tensorBuffers.acquire(data.size * 4)
        try {
            val bytes = lease.value
            bytes.clear()
            bytes.limit(lease.size)
            val buffer = bytes.asFloatBuffer()
            buffer.put(data)
            buffer.rewind()
            return TensorInput(OnnxTensor.createTensor(env, buffer, shape), lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    /** Pooled direct int32 input, with the same ownership rule as floats. */
    fun intsReusable(data: IntArray, vararg shape: Long): TensorInput {
        val lease = tensorBuffers.acquire(data.size * 4)
        try {
            val bytes = lease.value
            bytes.clear()
            bytes.limit(lease.size)
            val buffer = bytes.asIntBuffer()
            buffer.put(data)
            buffer.rewind()
            return TensorInput(OnnxTensor.createTensor(env, buffer, shape), lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    /** Pooled direct int64 input; unlike LongBuffer.wrap this avoids ORT's copy. */
    fun longsReusable(data: LongArray, vararg shape: Long): TensorInput {
        val lease = tensorBuffers.acquire(data.size * 8)
        try {
            val bytes = lease.value
            bytes.clear()
            bytes.limit(lease.size)
            val buffer = bytes.asLongBuffer()
            buffer.put(data)
            buffer.rewind()
            return TensorInput(OnnxTensor.createTensor(env, buffer, shape), lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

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

/**
 * Lock-free publication of the terminate action of the currently running
 * inference. [begin]/[end] are called from inside the run's synchronized
 * region; [terminateNow] is called from binder/cancel threads and must
 * return immediately even while a run is in flight — it only reads an
 * [AtomicReference], never the run monitor.
 */
internal class ActiveRunGate {
    private val active = AtomicReference<(() -> Unit)?>(null)

    /** Publish [action] as the live run's terminate handle. */
    fun begin(action: () -> Unit) {
        active.set(action)
    }

    /** Withdraw [action] if it is still the live one (a newer run may have replaced it). */
    fun end(action: () -> Unit) {
        active.compareAndSet(action, null)
    }

    /** Invoke the live run's terminate action, if any. Never blocks on a run. */
    fun terminateNow() {
        active.get()?.invoke()
    }
}
