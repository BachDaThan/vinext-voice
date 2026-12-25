package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mini-player waveform levels (Hạng mục 2): ring order, wrap-around,
 * in-progress bucket at the right edge, offset handling, reset.
 * Buckets are built with the minimum legal geometry (4 × 64 frames).
 */
class PcmLevelsTest {

    private val buckets = AmplitudeBuckets(buckets = 4, framesPerBucket = 64)

    /** PCM16 LE bytes where every frame has the given absolute value. */
    private fun pcm(absValue: Int, frames: Int): ByteArray {
        val out = ByteArray(frames * 2)
        for (i in 0 until frames) {
            out[i * 2] = absValue.toByte()
            out[i * 2 + 1] = (absValue shr 8).toByte()
        }
        return out
    }

    private fun snapshot(): FloatArray = FloatArray(4).also { buckets.snapshotInto(it) }

    private fun assertSnapshot(vararg expectedAbs: Int) {
        val snap = snapshot()
        for (i in expectedAbs.indices) {
            assertEquals("bucket $i", expectedAbs[i] / 32768f, snap[i], 1e-7f)
        }
    }

    @Test
    fun emptyBucketsReadAsSilence() {
        assertSnapshot(0, 0, 0, 0)
        assertEquals(0f, buckets.currentPeak(), 0.0f)
        assertEquals(4, buckets.size())
    }

    @Test
    fun partialBucketIsVisibleInCurrentPeakOnly() {
        buckets.offer(pcm(8000, 32), 0, 64)
        assertEquals(8000 / 32768f, buckets.currentPeak(), 1e-7f)
        // Nothing completed yet: snapshot stays silent (filled == 0).
        assertSnapshot(0, 0, 0, 0)
        buckets.offer(pcm(4000, 32), 0, 64) // completes bucket 0 with peak 8000
        assertSnapshot(8000, 0, 0, 0)
        assertEquals(0f, buckets.currentPeak(), 0.0f)
    }

    @Test
    fun ringWrapsOldestToNewest() {
        // Buckets: 8000, 16000, 24000, 32000, then 16000 overwrites the first.
        for (peak in listOf(8000, 16000, 24000, 32000, 16000)) {
            buckets.offer(pcm(peak, 64), 0, 128)
        }
        assertSnapshot(16000, 24000, 32000, 16000)
    }

    @Test
    fun inProgressBucketShowsAtRightEdgeWhenRingFull() {
        for (peak in listOf(8000, 16000, 24000, 32000)) {
            buckets.offer(pcm(peak, 64), 0, 128)
        }
        buckets.offer(pcm(20000, 10), 0, 20)
        val snap = snapshot()
        assertEquals(8000 / 32768f, snap[0], 1e-7f)
        assertEquals(20000 / 32768f, snap[3], 1e-7f) // pending replaces tail slot
    }

    @Test
    fun negativeFullScalePeaksAtOne() {
        buckets.offer(pcm(-32768, 64), 0, 128)
        assertSnapshot(32768, 0, 0, 0)
    }

    @Test
    fun offsetAndOddLengthsAreHandled() {
        val buf = ByteArray(8) + pcm(12000, 64) + byteArrayOf(0x7F)
        buckets.offer(buf, 8, 128)
        assertSnapshot(12000, 0, 0, 0)
        // Odd trailing byte is ignored (whole 16-bit frames only).
        buckets.offer(pcm(9000, 64), 0, 129)
        assertEquals(9000 / 32768f, snapshot()[1], 1e-7f)
        // Sub-frame offers are no-ops.
        buckets.offer(pcm(31000, 1), 0, 1)
        assertEquals(9000 / 32768f, snapshot()[1], 1e-7f)
    }

    @Test
    fun resetForgetsEverything() {
        buckets.offer(pcm(20000, 64), 0, 128)
        buckets.offer(pcm(20000, 10), 0, 20)
        buckets.reset()
        assertSnapshot(0, 0, 0, 0)
        assertEquals(0f, buckets.currentPeak(), 0.0f)
        buckets.offer(pcm(1000, 64), 0, 128)
        assertSnapshot(1000, 0, 0, 0)
        assertTrue(true)
    }

    @Test
    fun rejectsTooSmallGeometry() {
        try {
            AmplitudeBuckets(buckets = 3, framesPerBucket = 64)
            org.junit.Assert.fail("buckets >= 4 must be enforced")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            AmplitudeBuckets(buckets = 4, framesPerBucket = 32)
            org.junit.Assert.fail("framesPerBucket >= 64 must be enforced")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
