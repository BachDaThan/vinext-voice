package com.vinext.voice.synth

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.vinext.voice.OrtBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer

/** What the ONNX Runtime graphs of all engines share. */
internal object OrtSupport {

    private val env: OrtEnvironment get() = OrtEnvironment.getEnvironment()

    /** CPU only, like the SDKs: every shape is dynamic. */
    fun options(threads: Int): OrtSession.SessionOptions =
        OrtBackend.sessionOptions(OrtBackend.Provider.CPU, threads).apply {
            // Spinning worker threads burn battery between the short runs.
            addConfigEntry("session.intra_op.allow_spinning", "0")
        }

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
