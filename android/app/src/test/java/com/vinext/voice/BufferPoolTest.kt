package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferPoolTest {

    private fun pool(maxBuffers: Int = 4, maxBytes: Long = 1024, maxBufferBytes: Long = 1024) =
        BoundedBufferPool<ByteArray>(
            create = { ByteArray(it) },
            capacity = { it.size },
            maxBuffers = maxBuffers,
            maxBytes = maxBytes,
            maxBufferBytes = maxBufferBytes,
        )

    @Test
    fun aReleasedBufferCanBeReusedWithoutExposingItsCapacity() {
        val pool = pool()
        val first = pool.acquire(8)
        val backing = first.value
        first.value.fill(7)
        first.close()

        val second = pool.acquire(4)
        assertSame(backing, second.value)
        assertEquals(4, second.size)
        assertEquals(8, second.value.size)
        second.close()
    }

    @Test
    fun anOutstandingLeaseIsNeverHandedToAnotherOwner() {
        val pool = pool()
        val first = pool.acquire(8)
        val second = pool.acquire(8)
        assertNotSame(first.value, second.value)
        first.close()
        val third = pool.acquire(8)
        assertSame(first.value, third.value)
        assertNotSame(second.value, third.value)
        second.close()
        third.close()
    }

    @Test
    fun retainedMemoryAndBufferCountAreBounded() {
        val pool = pool(maxBuffers = 1, maxBytes = 16, maxBufferBytes = 16)
        val first = pool.acquire(16)
        val second = pool.acquire(16)
        first.close()
        second.close()
        assertEquals(1, pool.idleCount)
        assertEquals(16, pool.retainedByteCount)

        val oversized = pool.acquire(32)
        oversized.close()
        assertEquals(1, pool.idleCount)
        assertEquals(16, pool.retainedByteCount)
        assertTrue(pool.retainedByteCount <= 16)
    }

    @Test
    fun clearOnlyDropsIdleBuffersAndCloseIsIdempotent() {
        val pool = pool()
        val outstanding = pool.acquire(8)
        pool.clear()
        outstanding.close()
        outstanding.close()
        assertEquals(1, pool.idleCount)
        assertEquals(8, pool.retainedByteCount)
        pool.clear()
        assertEquals(0, pool.idleCount)
        assertEquals(0, pool.retainedByteCount)
    }
}
