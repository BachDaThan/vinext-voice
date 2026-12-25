package com.vinext.voice

import java.io.File
import java.security.MessageDigest
import java.util.LinkedHashMap

/**
 * LRU disk cache for rendered PCM, so re-reading a passage renders nothing.
 *
 * Entries are indexed by file name (the SHA-256 of the key) and the index is
 * rebuilt from the directory, oldest first, so files of earlier runs still
 * count towards [maxBytes] and get evicted. Files are written to `.part` then
 * renamed, so a crash never leaves a half-file that would be served as valid.
 */
class LruArtifactCache(
    private val dir: File,
    private val maxBytes: Long,
) {
    // accessOrder = true -> iteration order is least-recently-USED first
    private val sizes = LinkedHashMap<String, Long>(16, 0.75f, true)
    private var total: Long = 0L
    private val lock = Any()

    init {
        val (partial, files) = dir.listFiles().orEmpty().partition { it.name.endsWith(".part") }
        partial.forEach { it.delete() }
        for (f in files.sortedBy { it.lastModified() }) {
            sizes[f.name] = f.length()
            total += f.length()
        }
        evictToFit()
    }

    /** Evict least-recently-used entries until both bounds hold. */
    private fun evictToFit() {
        val it = sizes.entries.iterator()
        while ((sizes.size > MAX_ENTRIES || total > maxBytes) && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            File(dir, eldest.key).delete()
            total -= eldest.value
        }
    }

    private fun nameOf(key: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun get(key: String): ByteArray? = synchronized(lock) {
        val name = nameOf(key)
        if (sizes[name] == null) return null // the lookup bumps recency
        val file = File(dir, name)
        if (!file.isFile) { // the system may clear cacheDir at any time
            total -= sizes.remove(name) ?: 0L
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        file.readBytes()
    }

    fun put(key: String, bytes: ByteArray) = synchronized(lock) {
        dir.mkdirs()
        val name = nameOf(key)
        val tmp = File(dir, "$name.part")
        tmp.writeBytes(bytes)
        total -= sizes.remove(name) ?: 0L
        val file = File(dir, name)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes) // fallback: same filesystem in practice
            tmp.delete()
        }
        sizes[name] = bytes.size.toLong()
        total += bytes.size
        evictToFit()
    }

    fun size(): Int = synchronized(lock) { sizes.size }

    fun totalBytes(): Long = synchronized(lock) { total }

    /** Evict least-recently-used entries after reading, without touching a
     *  file that is being written. A zero bound empties the cache, including
     *  zero-byte entries; a positive bound keeps the most recent entries. */
    fun trim(maxBytes: Long = 0L) = synchronized(lock) {
        require(maxBytes >= 0) { "cache bound must not be negative" }
        val it = sizes.entries.iterator()
        while (it.hasNext() && (total > maxBytes || (maxBytes == 0L && sizes.isNotEmpty()))) {
            val eldest = it.next()
            it.remove()
            File(dir, eldest.key).delete()
            total -= eldest.value
        }
    }

    fun clear() = synchronized(lock) {
        for (name in sizes.keys) File(dir, name).delete()
        sizes.clear()
        total = 0L
    }

    companion object {
        const val MAX_ENTRIES = 512
    }
}
