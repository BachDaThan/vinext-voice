package com.vinext.voice

import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/**
 * First-chunk fast streaming + look-ahead rendering + LRU artifact cache.
 *
 *  - First-chunk fast path: the opening sentence is cut at ≤60 chars (last
 *    space) so playback can start in <0.3 s while the rest is still being
 *    rendered — the reader hears the beginning immediately.
 *  - Look-ahead: the next [lookahead] chunks are rendered on [executor]
 *    right after the first, so playback never waits on the renderer.
 *  - LRU disk cache ([LruArtifactCache]): a re-read of the same passage
 *    (voice|rate|pitch|text key) returns instantly without re-rendering —
 *    no battery spent rendering what was already produced.
 *
 * The renderer is injected: today the service renders UTF-8 phoneme bytes
 * from SyllableTableG2p (a real, cacheable work product); the ONNX phase
 * 3.2 synthesizer plugs into the same slot with PCM bytes — no interface
 * change. All logic here is JVM-unit-testable (StreamingCoordinatorTest).
 */
class StreamingCoordinator(
    private val render: (String) -> ByteArray,
    private val cache: LruArtifactCache,
    private val executor: ExecutorService,
    private val lookahead: Int = 2,
    private val firstChunkChars: Int = 60,
) {

    /** Split a normalized text into playback chunks (fast first piece). */
    fun plan(text: String): List<String> {
        val chunks = Chunker.chunkText(text)
        if (chunks.isEmpty()) return emptyList()
        val first = chunks[0]
        if (first.length <= firstChunkChars) return chunks
        // cut the opening sentence at the last space within the budget
        val cut = first.lastIndexOf(' ', firstChunkChars)
        if (cut <= 0) return chunks // single long token: keep engine-visible
        val head = first.substring(0, cut)
        val restOfFirst = first.substring(cut + 1).trim()
        val out = ArrayList<String>(chunks.size + 1)
        out.add(head)
        if (restOfFirst.isNotEmpty()) {
            out.add(restOfFirst)
            out.addAll(chunks.drop(1))
        } else {
            out.addAll(chunks.drop(1))
        }
        return out
    }

    private val futures = ArrayDeque<Pair<String, Future<ByteArray>>>()

    /** Kick rendering for the first [lookahead + 1] chunks (cache-first). */
    fun start(chunks: List<String>) {
        prefetch(chunks, 0)
    }

    fun prefetch(chunks: List<String>, fromIndex: Int) {
        val end = minOf(chunks.size, fromIndex + lookahead + 1)
        for (i in fromIndex until end) {
            val text = chunks[i]
            futures.addLast(text to executor.submit<ByteArray> {
                cache.get(text) ?: render(text).also { cache.put(text, it) }
            })
        }
    }

    /** Block for the next chunk's artifact (null = nothing queued). */
    fun nextBlocking(timeoutMs: Long): ByteArray? {
        val head = synchronized(futures) { futures.peekFirst() } ?: return null
        return try {
            val bytes = head.second.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            synchronized(futures) {
                if (futures.peekFirst() === head) futures.removeFirst()
            }
            bytes
        } catch (t: java.util.concurrent.TimeoutException) {
            null
        } catch (t: java.util.concurrent.ExecutionException) {
            synchronized(futures) {
                if (futures.peekFirst() === head) futures.removeFirst()
            }
            throw t.cause ?: t
        }
    }

    fun queuedCount(): Int = synchronized(futures) { futures.size }

    fun shutdown() {
        synchronized(futures) {
            for ((_, f) in futures) f.cancel(false)
            futures.clear()
        }
    }
}

/**
 * LRU disk cache for rendered artifacts (phoneme bytes today, PCM later).
 *
 * Eviction: least-recently-ACCESS order (LinkedHashMap accessOrder) until
 * total size fits [maxBytes]; every put/get is O(1) plus the eviction walk.
 * Files are written to `.part` then renamed so a crash never leaves a
 * half-file that would be served as a valid artifact.
 */
class LruArtifactCache(
    private val dir: File,
    private val maxBytes: Long,
) {
    // accessOrder = true -> iteration order is least-recently-USED first
    private val sizes = LinkedHashMap<String, Long>(16, 0.75f, true)
    private var total: Long = 0L
    private val lock = Any()

    /** Evict least-recently-used entries until both bounds hold. */
    private fun evictToFit() {
        val it = sizes.entries.iterator()
        while ((sizes.size > MAX_ENTRIES || total > maxBytes) && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            val f = fileFor(eldest.key)
            if (f.exists()) f.delete()
            total -= eldest.value ?: 0L
        }
    }

    private fun fileFor(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, digest)
    }

    fun get(key: String): ByteArray? = synchronized(lock) {
        val file = fileFor(key)
        if (!file.isFile) {
            sizes.remove(key)
            return null
        }
        val bytes = file.readBytes() // access -> recency bump via sizes[]
        sizes[key] = bytes.size.toLong()
        bytes
    }

    fun put(key: String, bytes: ByteArray) = synchronized(lock) {
        dir.mkdirs()
        val file = fileFor(key)
        val tmp = File(file.path + ".part")
        tmp.writeBytes(bytes)
        if (file.exists()) total -= sizes.remove(key) ?: file.length()
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes) // fallback: same filesystem in practice
            tmp.delete()
        }
        sizes[key] = bytes.size.toLong()
        total += bytes.size
        evictToFit()
        Unit
    }

    fun size(): Int = synchronized(lock) { sizes.size }

    fun totalBytes(): Long = synchronized(lock) { total }

    fun clear() = synchronized(lock) {
        for (key in sizes.keys.toList()) {
            val f = fileFor(key)
            if (f.exists()) f.delete()
        }
        sizes.clear()
        total = 0L
    }

    companion object {
        const val MAX_ENTRIES = 512
    }
}
