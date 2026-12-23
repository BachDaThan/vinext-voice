package com.vinext.voice.synth

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/** Reads the numeric arrays of a NumPy `.npz` archive as float32. */
object NpzReader {

    class Array(val shape: IntArray, val data: FloatArray)

    // ZipFile, not ZipInputStream: NumPy writes zip64 local headers, which
    // older Android ZipInputStreams reject. The central directory is plain.
    fun read(file: File): Map<String, Array> = ZipFile(file).use { zip ->
        val out = HashMap<String, Array>()
        for (entry in zip.entries()) {
            if (!entry.name.endsWith(".npy")) continue
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            out[entry.name.removeSuffix(".npy")] = parse(bytes, entry.name)
        }
        out
    }

    private val DESCR = Regex("'descr':\\s*'([^']+)'")
    private val SHAPE = Regex("'shape':\\s*\\(([^)]*)\\)")

    private fun parse(bytes: ByteArray, name: String): Array {
        require(bytes.size > 10 && bytes[0] == 0x93.toByte() && bytes[1] == 'N'.code.toByte()) {
            "$name is not a .npy array"
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(8)
        val headerLen = if (bytes[6].toInt() == 1) buf.short.toInt() and 0xFFFF else buf.int
        val header = String(bytes, buf.position(), headerLen, Charsets.ISO_8859_1)
        buf.position(buf.position() + headerLen)
        require("'fortran_order': False" in header) { "$name: Fortran order is unsupported" }

        val descr = DESCR.find(header)?.groupValues?.get(1) ?: error("$name: no dtype")
        val shape = (SHAPE.find(header)?.groupValues?.get(1) ?: error("$name: no shape"))
            .split(',').mapNotNull { it.trim().toIntOrNull() }.toIntArray()
        val n = shape.fold(1) { a, b -> a * b }
        val data = when (descr) {
            "<f4" -> FloatArray(n) { buf.float }
            "<f8" -> FloatArray(n) { buf.double.toFloat() }
            "<f2" -> FloatArray(n) { half(buf.short.toInt() and 0xFFFF) }
            "<i4" -> FloatArray(n) { buf.int.toFloat() }
            "<i8" -> FloatArray(n) { buf.long.toFloat() }
            else -> error("$name: unsupported dtype $descr")
        }
        return Array(shape, data)
    }

    private fun half(h: Int): Float {
        val sign = if (h and 0x8000 != 0) -1f else 1f
        val exp = h shr 10 and 0x1F
        val man = h and 0x3FF
        return sign * when (exp) {
            0 -> man * 5.9604645e-8f // 2^-24
            31 -> if (man == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> Float.fromBits((exp + 112 shl 23) or (man shl 13))
        }
    }
}
