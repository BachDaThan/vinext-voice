package com.vinext.voice.synth

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.vinext.voice.OrtBackend
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** [NanoGraphs] on ONNX Runtime. CPU only, like the SDK: every shape is dynamic. */
class OrtNanoGraphs(dir: File, threads: Int) : NanoGraphs {

    private val env = OrtEnvironment.getEnvironment()
    private val opened = ArrayList<OrtSession>()

    private val textEncoder: OrtSession
    private val durationPredictor: OrtSession
    private val vectorEstimator: OrtSession
    private val codecDecoder: OrtSession

    init {
        try {
            OrtBackend.sessionOptions(OrtBackend.Provider.CPU, threads).use { options ->
                // Spinning worker threads burn battery between the short runs.
                options.addConfigEntry("session.intra_op.allow_spinning", "0")
                fun open(name: String) =
                    env.createSession(File(dir, name).path, options).also { opened += it }
                textEncoder = open("text_encoder.onnx")
                durationPredictor = open("duration_predictor.onnx")
                vectorEstimator = open("vector_estimator.onnx")
                codecDecoder = open("codec_decoder.onnx")
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private class Cond(
        val context: OnnxTensor,
        val mask: OnnxTensor,
        val speaker: OnnxTensor,
        val style: OnnxTensor,
    ) : NanoGraphs.Conditioning {
        override fun close() {
            context.close()
            mask.close()
            speaker.close()
            style.close()
        }
    }

    override fun encode(
        ids: LongArray,
        speaker: FloatArray,
        style: FloatArray,
    ): NanoGraphs.Conditioning {
        val styleTensor = floats(style, 1, STYLE_ROWS, style.size.toLong() / STYLE_ROWS)
        val context = OnnxTensor.createTensor(
            env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong()),
        ).use { idTensor ->
            textEncoder.run(mapOf("ids" to idTensor, "style" to styleTensor)).use { r ->
                val out = r[0] as OnnxTensor
                floats(toArray(out), *out.info.shape)
            }
        }
        // No padding here, so every position is valid.
        val valid = ByteBuffer.allocateDirect(ids.size)
        repeat(ids.size) { valid.put(1) }
        valid.rewind()
        return Cond(
            context = context,
            mask = OnnxTensor.createTensor(
                env, valid, longArrayOf(1, ids.size.toLong()), OnnxJavaType.BOOL,
            ),
            speaker = floats(speaker, 1, speaker.size.toLong()),
            style = styleTensor,
        )
    }

    override fun logDuration(cond: NanoGraphs.Conditioning): Float {
        val c = cond as Cond
        return durationPredictor.run(
            mapOf("ctx" to c.context, "ctx_mask" to c.mask, "spk" to c.speaker),
        ).use { (it[0] as OnnxTensor).floatBuffer.get(0) }
    }

    override fun velocity(
        x: FloatArray,
        frames: Int,
        t: Float,
        cond: NanoGraphs.Conditioning,
    ): FloatArray {
        val c = cond as Cond
        return latent(x, frames).use { xTensor ->
            floats(floatArrayOf(t), 1).use { tTensor ->
                vectorEstimator.run(
                    mapOf(
                        "x" to xTensor, "t" to tTensor, "ctx" to c.context,
                        "ctx_mask" to c.mask, "spk" to c.speaker, "style" to c.style,
                    ),
                ).use { toArray(it[0] as OnnxTensor) }
            }
        }
    }

    override fun decode(x: FloatArray, frames: Int): FloatArray =
        latent(x, frames).use { xTensor ->
            codecDecoder.run(mapOf("x" to xTensor)).use { toArray(it[0] as OnnxTensor) }
        }

    override fun close() {
        opened.forEach { it.close() }
        opened.clear()
    }

    private fun latent(x: FloatArray, frames: Int) =
        floats(x, 1, NanoSynthesizer.LATENT_DIM.toLong(), frames.toLong())

    /** Direct buffer: ONNX Runtime then reads it without another copy. */
    private fun floats(data: FloatArray, vararg shape: Long): OnnxTensor {
        val buf: FloatBuffer = ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(data)
        buf.rewind()
        return OnnxTensor.createTensor(env, buf, shape)
    }

    private fun toArray(t: OnnxTensor): FloatArray {
        val buf = t.floatBuffer
        return FloatArray(buf.remaining()).also { buf.get(it) }
    }

    private companion object {
        const val STYLE_ROWS = 50L
    }
}
