package com.vinext.voice.synth

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One VieNeu Nano preset voice: x-vector plus style tokens (row-major). */
class NanoVoice(val name: String, val speaker: FloatArray, val style: FloatArray)

/**
 * The preset voices shipped in assets/voices/nano_voices.bin, written by
 * scripts/gen_nano_assets.py from the VieNeu SDK (Apache-2.0):
 * `VNV1`, int32 header length, JSON header, then float32 LE per voice.
 */
class NanoVoices private constructor(private val voices: Map<String, NanoVoice>) {

    val names: Set<String> get() = voices.keys

    operator fun get(name: String): NanoVoice? = voices[name]

    companion object {
        fun parse(bytes: ByteArray): NanoVoices {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }.decodeToString()
            require(magic == "VNV1") { "bad voice file magic: $magic" }
            val header = JSONObject(ByteArray(buf.int).also { buf.get(it) }.decodeToString())
            val speakerDim = header.getInt("speaker_dim")
            val styleSize = header.getInt("style_rows") * header.getInt("style_cols")
            val names = header.getJSONArray("names")
            val out = LinkedHashMap<String, NanoVoice>()
            for (i in 0 until names.length()) {
                val name = names.getString(i)
                out[name] = NanoVoice(
                    name,
                    FloatArray(speakerDim) { buf.float },
                    FloatArray(styleSize) { buf.float },
                )
            }
            require(!buf.hasRemaining()) { "trailing bytes in voice file" }
            return NanoVoices(out)
        }
    }
}
