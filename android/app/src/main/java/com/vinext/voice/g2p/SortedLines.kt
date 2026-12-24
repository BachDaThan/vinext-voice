package com.vinext.voice.g2p

import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * A big read-only dictionary: gzipped "key<TAB>value" lines, sorted by the
 * bytes of the key. It is searched in place, because a HashMap of this many
 * strings would need several times the memory.
 */
class SortedLines(gzip: ByteArray) {

    /** The last four bytes of a gzip file are the unpacked size, so the memory
     * is taken once instead of by growing and copying. */
    private val data = ByteArray(ByteBuffer.wrap(gzip).order(ByteOrder.LITTLE_ENDIAN).getInt(gzip.size - 4)).also {
        DataInputStream(GZIPInputStream(gzip.inputStream(), 1 shl 16)).use { input -> input.readFully(it) }
    }

    operator fun contains(key: String): Boolean = find(key) >= 0

    operator fun get(key: String): String? {
        val at = find(key)
        if (at < 0) return null
        var end = at
        while (data[end] != NEWLINE) end++
        return String(data, at, end - at, Charsets.UTF_8)
    }

    /** Where the value of [key] starts, or -1. */
    private fun find(key: String): Int {
        val wanted = key.toByteArray()
        var lo = 0
        var hi = data.size
        while (lo < hi) {
            var line = (lo + hi) ushr 1
            while (line > lo && data[line - 1] != NEWLINE) line--
            var i = 0
            while (i < wanted.size && data[line + i] == wanted[i]) i++
            val c = data[line + i]
            when {
                i == wanted.size && c == TAB -> return line + i + 1
                // TAB sorts before every key character, like the end of a key.
                i == wanted.size || (c != TAB && (c.toInt() and 0xFF) > (wanted[i].toInt() and 0xFF)) -> hi = line
                else -> {
                    lo = line + i
                    while (data[lo] != NEWLINE) lo++
                    lo++
                }
            }
        }
        return -1
    }

    private companion object {
        const val TAB = '\t'.code.toByte()
        const val NEWLINE = '\n'.code.toByte()
    }
}
