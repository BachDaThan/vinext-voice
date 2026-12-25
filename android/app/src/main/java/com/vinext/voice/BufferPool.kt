package com.vinext.voice

import java.util.ArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A small, thread-safe pool for reusable native-facing buffers.
 *
 * A lease owns its buffer until [BufferLease.close]. The pool never hands the
 * same buffer to two leases: acquiring removes it from the idle list, and
 * releasing puts it back only after the owner has finished with it. Buffers
 * larger than the request are allowed; callers use [BufferLease.size] rather
 * than the backing array's capacity.
 *
 * Only idle buffers are bounded. In-flight buffers remain owned by their
 * callers, which is what makes cancellation and sink hand-off safe. [clear]
 * drops idle buffers without touching outstanding leases.
 */
internal class BoundedBufferPool<T : Any>(
    private val create: (Int) -> T,
    private val capacity: (T) -> Int,
    private val elementBytes: Int = 1,
    private val maxBuffers: Int = 4,
    private val maxBytes: Long = 8L * 1024 * 1024,
    private val maxBufferBytes: Long = 1L * 1024 * 1024,
) {
    private class Entry<T : Any>(val value: T, val bytes: Long)

    private val lock = Any()
    private val idle = ArrayList<Entry<T>>()
    private var retainedBytes = 0L

    init {
        require(elementBytes > 0)
        require(maxBuffers > 0)
        require(maxBytes >= 0)
        require(maxBufferBytes >= 0)
    }

    /** Borrow a buffer with at least [requested] elements. */
    fun acquire(requested: Int): BufferLease<T> {
        require(requested >= 0) { "buffer size must not be negative" }
        val wantedBytes = requested.toLong() * elementBytes
        val reused = synchronized(lock) {
            var best = -1
            for (i in idle.indices) {
                val bytes = idle[i].bytes
                if (bytes >= wantedBytes && (best < 0 || bytes < idle[best].bytes)) best = i
            }
            if (best < 0) null else {
                val entry = idle.removeAt(best)
                retainedBytes -= entry.bytes
                entry
            }
        }
        return BufferLease(reused?.value ?: create(requested), requested, ::release)
    }

    private fun release(value: T) {
        val bytes = capacity(value).toLong() * elementBytes
        synchronized(lock) {
            if (bytes <= maxBufferBytes && idle.size < maxBuffers &&
                retainedBytes + bytes <= maxBytes
            ) {
                idle += Entry(value, bytes)
                retainedBytes += bytes
            }
        }
    }

    /** Drop idle buffers; outstanding leases can still return their buffers. */
    fun clear() = synchronized(lock) {
        retainedBytes -= idle.sumOf { it.bytes }
        idle.clear()
    }

    internal val idleCount: Int get() = synchronized(lock) { idle.size }
    internal val retainedByteCount: Long get() = synchronized(lock) { retainedBytes }
}

/** An owned buffer. Closing is idempotent and returns the buffer to its pool. */
internal class BufferLease<T : Any> internal constructor(
    val value: T,
    /** Number of elements valid in [value], which may be smaller than capacity. */
    val size: Int,
    private val onRelease: (T) -> Unit,
) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (released.compareAndSet(false, true)) onRelease(value)
    }
}
